package com.watch.xiaozhi;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;

import java.io.ByteArrayOutputStream;

/** 静默拍照：AI 调 take_photo 工具时用（无预览界面、不响快门）。
 *
 *  功耗优先：相机【用完即释放】，平时完全断电，调用时才拉起。
 *  提速手段：
 *  - 抓预览帧而非 takePicture（takePicture 在这颗 MTK 上要 1.7 秒）；
 *  - 开相机后丢前几帧（自动曝光/白平衡收敛），抓第 4 帧，总耗时 ~1 秒；
 *  - 预览分辨率 1280，出图 q60（上传体积优先，VLM 识别够清晰）；
 *  - 场景 AUTO + 曝光补偿 +1（sports 高速快门在室内会欠曝发黑）。 */
final class XzCam {

    private static final Object lock = new Object();

    private XzCam() { }

    /** 阻塞拍照，返回 JPEG 字节；失败返回 null。调用方需在后台线程。
     *  冷启动 ~1 秒：开相机 → 起预览 → 丢 3 帧 → 抓第 4 帧转 JPEG → 释放。 */
    static byte[] takePhoto() {
        synchronized (lock) {
            Camera cam = null;
            try {
                long t0 = System.currentTimeMillis();
                cam = Camera.open(0);
                Camera.Parameters p = cam.getParameters();
                Camera.Size pv = null;
                for (Camera.Size s : p.getSupportedPreviewSizes()) {
                    if (s.width <= 1280 && s.height <= 1280
                            && (pv == null || s.width * s.height > pv.width * pv.height))
                        pv = s;
                }
                final int pw, ph;
                if (pv != null) {
                    p.setPreviewSize(pv.width, pv.height);
                    pw = pv.width;
                    ph = pv.height;
                } else {
                    pw = p.getPreviewSize().width;
                    ph = p.getPreviewSize().height;
                }
                try {
                    if (p.getSupportedPreviewFormats() != null
                            && p.getSupportedPreviewFormats().contains(ImageFormat.NV21))
                        p.setPreviewFormat(ImageFormat.NV21);
                    if (p.getSupportedSceneModes() != null
                            && p.getSupportedSceneModes().contains("auto"))
                        p.setSceneMode("auto");
                    int ev = p.getMaxExposureCompensation();
                    if (ev > 0) p.setExposureCompensation(Math.min(1, ev));
                    p.setAntibanding(Camera.Parameters.ANTIBANDING_50HZ);
                } catch (Exception ignore) { }
                cam.setParameters(p);
                cam.setDisplayOrientation(90);
                cam.setPreviewTexture(new android.graphics.SurfaceTexture(0));

                final byte[][] out = new byte[1][];
                final int[] count = new int[1];
                // 丢前 3 帧（AE/AWB 收敛），第 4 帧转 JPEG；1.5 秒兜底超时
                cam.setPreviewCallback(new Camera.PreviewCallback() {
                    @Override public void onPreviewFrame(byte[] data, Camera c) {
                        synchronized (lock) {
                            if (out[0] != null) return;
                            if (++count[0] < 4) return;   // 丢前 3 帧
                            try {
                                YuvImage yuv = new YuvImage(data, ImageFormat.NV21, pw, ph, null);
                                ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
                                yuv.compressToJpeg(new Rect(0, 0, pw, ph), 60, bos);
                                out[0] = bos.toByteArray();
                            } catch (Throwable t) {
                                android.util.Log.e("XzCam", "转 JPEG 失败", t);
                            }
                            c.setPreviewCallback(null);
                            lock.notifyAll();
                        }
                    }
                });
                cam.startPreview();
                long deadline = System.currentTimeMillis() + 1500;
                while (out[0] == null && System.currentTimeMillis() < deadline) {
                    lock.wait(100);
                }
                android.util.Log.i("XzCam", "拍照 " + (out[0] != null ? out[0].length + "B" : "null")
                        + "，" + count[0] + " 帧，耗时 "
                        + (System.currentTimeMillis() - t0) + "ms");
                return out[0];
            } catch (Throwable t) {
                android.util.Log.e("XzCam", "takePhoto 失败", t);
                return null;
            } finally {
                if (cam != null) {
                    try { cam.stopPreview(); } catch (Exception ignore) { }
                    try { cam.setPreviewCallback(null); } catch (Exception ignore) { }
                    try { cam.release(); } catch (Exception ignore) { }
                }
            }
        }
    }
}
