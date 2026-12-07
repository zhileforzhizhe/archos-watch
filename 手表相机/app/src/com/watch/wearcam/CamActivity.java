/*
 * WearCam —— 手表专用相机（Archos teemo 240x240）
 * 特性：
 *  - 中文界面、nosensor 锁定方向（本机加速度计轴向与面板不一致，禁跟随传感器）
 *  - 清晰度最大化：直接选传感器最大分辨率 + JPEG 质量 100（原系统相机为低目标分辨率）
 *  - 自动对焦（continuous-picture 优先），定焦模组自动降级直拍
 *  - 大快门按钮适配 240 方屏，照片存 DCIM/Camera
 *  - 注册 IMAGE_CAPTURE，可作为系统相机被第三方调用
 */
package com.watch.wearcam;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.Manifest;
import android.media.MediaScannerConnection;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class CamActivity extends Activity implements SurfaceHolder.Callback,
        View.OnClickListener {

    private static final String TAG = "WearCam";
    private static final int REQ_PERM = 1;

    private SurfaceView sv;
    private Camera cam;
    private boolean capturing, surfaceReady, permOk;
    private TextView info;
    private Button shutter, flip;
    private int camId = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        permOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        if (!permOk) {
            requestPermissions(new String[]{Manifest.permission.CAMERA,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERM);
        }

        FrameLayout root = new FrameLayout(this);
        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        sv.getHolder().setType(SurfaceHolder.SURFACE_TYPE_PUSH_BUFFERS);
        root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 左上角分辨率信息（验证清晰度用）
        info = new TextView(this);
        info.setTextColor(0xFFFFFFFF);
        info.setShadowLayer(3, 0, 0, 0xFF000000);
        info.setTextSize(9);
        info.setPadding(6, 4, 6, 4);
        root.addView(info, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.LEFT));

        // 底部中央大快门
        shutter = makeRoundButton(78, 0x66000000, 6, 0xFFFFFFFF, 0xFFFF5A5F);
        shutter.setOnClickListener(this);
        FrameLayout.LayoutParams lpS = new FrameLayout.LayoutParams(78, 78, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lpS.bottomMargin = 26;
        root.addView(shutter, lpS);

        // 右下角前后切换（仅多摄时显示）
        flip = makeRoundButton(52, 0x88000000, 3, 0xFFFFFFFF, 0x00000000);
        flip.setText("切");
        flip.setTextColor(0xFFFFFFFF);
        flip.setTextSize(13);
        flip.setOnClickListener(this);
        FrameLayout.LayoutParams lpF = new FrameLayout.LayoutParams(52, 52, Gravity.BOTTOM | Gravity.RIGHT);
        lpF.rightMargin = 12;
        lpF.bottomMargin = 14;
        root.addView(flip, lpF);
        flip.setVisibility(Camera.getNumberOfCameras() > 1 ? View.VISIBLE : View.GONE);

        setContentView(root);
    }

    private Button makeRoundButton(int size, int bg, int strokeW, int strokeC, int innerC) {
        Button btn = new Button(this);
        btn.setPadding(0, 0, 0, 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(bg);
        gd.setStroke(strokeW, strokeC);
        btn.setBackground(gd);
        if (innerC != 0) {
            GradientDrawable inner = new GradientDrawable();
            inner.setShape(GradientDrawable.OVAL);
            inner.setColor(innerC);
            android.graphics.drawable.LayerDrawable ld =
                    new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                            gd, new android.graphics.drawable.InsetDrawable(inner, strokeW + 8)});
            btn.setBackground(ld);
        }
        return btn;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERM) {
            permOk = true;
            for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) permOk = false;
            if (permOk && surfaceReady) openCamera();
            else if (!permOk) { toast("需要相机权限"); finish(); }
        }
    }

    // ---------------------------------------------------------------- 相机

    @Override
    public void surfaceCreated(SurfaceHolder h) { }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
        surfaceReady = true;
        if (permOk && cam == null) openCamera();
        else if (cam != null) layoutPreview();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        releaseCamera();
    }

    private void openCamera() {
        if (cam != null) return;
        try {
            cam = Camera.open(camId);
        } catch (Exception e) {
            toast("无法打开相机");
            finish();
            return;
        }
        try {
            Camera.Parameters p = cam.getParameters();
            // 清晰度最大化：直接取最大分辨率的拍照尺寸
            Camera.Size pic = maxSize(p.getSupportedPictureSizes());
            if (pic != null) p.setPictureSize(pic.width, pic.height);
            // 预览取 1280x720 档（240 屏取景细腻度与性能的平衡；800x480 取景偏糊）
            Camera.Size pre = nearSize(p.getSupportedPreviewSizes(), 1280 * 720);
            if (pre != null) p.setPreviewSize(pre.width, pre.height);
            p.setJpegQuality(100);
            p.setWhiteBalance(Camera.Parameters.WHITE_BALANCE_AUTO);
            List<String> fm = p.getSupportedFocusModes();
            if (fm != null) {
                if (fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (fm.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
            cam.setParameters(p);
            cam.setDisplayOrientation(90);
            cam.setPreviewDisplay(sv.getHolder());
            cam.startPreview();
            layoutPreview();   // 关键：首次打开即按比例布局，否则 4:3 画面被拉伸填满方屏
            if (pic != null) info.setText("分辨率 " + pic.width + "x" + pic.height);
        } catch (Exception e) {
            android.util.Log.e(TAG, "openCamera fail", e);
            toast("相机启动失败");
            releaseCamera();
        }
    }

    /** 直接选面积最大的尺寸 */
    private Camera.Size maxSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = sizes.get(0);
        for (Camera.Size s : sizes) {
            if (s.width * s.height > best.width * best.height) best = s;
        }
        return best;
    }

    /** 选面积最接近目标的尺寸（用于预览） */
    private Camera.Size nearSize(List<Camera.Size> sizes, int targetArea) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = sizes.get(0);
        long bestD = Long.MAX_VALUE;
        for (Camera.Size s : sizes) {
            long d = Math.abs((long) s.width * s.height - targetArea);
            if (d < bestD) { bestD = d; best = s; }
        }
        return best;
    }

    private void releaseCamera() {
        if (cam != null) {
            try { cam.stopPreview(); } catch (Exception ignore) { }
            try { cam.release(); } catch (Exception ignore) { }
            cam = null;
        }
    }

    /** setDisplayOrientation(90) 后按比例铺满屏幕（center-crop） */
    private void layoutPreview() {
        if (cam == null) return;
        Camera.Size ps;
        try { ps = cam.getParameters().getPreviewSize(); } catch (Exception e) { return; }
        if (ps == null) return;
        int cw = sv.getWidth(), ch = sv.getHeight();
        if (cw == 0 || ch == 0) return;
        int dispW = ps.height, dispH = ps.width;   // 旋转 90° 后的显示尺寸
        float sc = Math.max(cw / (float) dispW, ch / (float) dispH);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sv.getLayoutParams();
        int lw = Math.round(dispW * sc), lh = Math.round(dispH * sc);
        if (lp.width != lw || lp.height != lh) {
            lp.width = lw;
            lp.height = lh;
            lp.leftMargin = (cw - lw) / 2;
            lp.topMargin = (ch - lh) / 2;
            sv.setLayoutParams(lp);
        }
    }

    // ---------------------------------------------------------------- 拍照

    @Override
    public void onClick(View v) {
        if (v == flip) {
            camId = (camId + 1) % Camera.getNumberOfCameras();
            releaseCamera();
            openCamera();
            return;
        }
        if (v == shutter) {
            if (cam == null || capturing) return;
            capturing = true;
            try {
                cam.autoFocus(new Camera.AutoFocusCallback() {
                    @Override public void onAutoFocus(boolean ok, Camera c) { snap(); }
                });
            } catch (Exception e) {
                snap();
            }
        }
    }

    private void snap() {
        if (cam == null) { capturing = false; return; }
        try {
            cam.takePicture(null, null, new Camera.PictureCallback() {
                @Override public void onPictureTaken(byte[] data, Camera c) {
                    capturing = false;
                    String path = save(data);
                    if (path != null) toast("已保存 " + new File(path).getName());
                    try { c.startPreview(); } catch (Exception ignore) { }
                }
            });
        } catch (Exception e) {
            capturing = false;
            toast("拍照失败");
        }
    }

    private String save(byte[] data) {
        if (data == null) return null;
        try {
            File dir = new File(android.os.Environment
                    .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DCIM), "Camera");
            if (!dir.exists()) dir.mkdirs();
            String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date()) + ".jpg";
            File f = new File(dir, name);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(data);
            fos.close();
            MediaScannerConnection.scanFile(this, new String[]{f.getAbsolutePath()}, null, null);
            return f.getAbsolutePath();
        } catch (Exception e) {
            android.util.Log.e(TAG, "save fail", e);
            toast("保存失败");
            return null;
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        releaseCamera();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (surfaceReady && permOk && cam == null) openCamera();
    }
}
