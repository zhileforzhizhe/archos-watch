package com.watch.deepseek;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.util.List;

/** 拍照界面：Camera1 API，后置摄像头，适配 240x240 方屏。
 *  快门支持：屏幕按钮 + 侧边电源键（点一下拍一张）。
 *  电源键方案（Android 7.1.1 上电源键通常被系统拦截不下发）：
 *  ① 若固件把 KEYCODE_POWER/WAKEUP 下发到前台 app，直接拦截当快门；
 *  ② 否则监听 ACTION_SCREEN_OFF（按电源键关屏的瞬间），抢在释放相机前
 *     直接 takePicture，拍完亮屏即见确认页。两种路径互不重复。 */
public class CameraActivity extends Activity implements SurfaceHolder.Callback {

    private static final String TAG = "WatchDS";

    /** 是否有相机实例存活。快捷按钮服务据此跳过「拍照」触发——
     *  相机在前后台期间（含双击电源键抢拍的灭屏窗口）电源键归相机的抢拍逻辑管，
     *  用存活而非 resumed 判断：灭屏时 activity 只是 paused，实例还活着。 */
    private static volatile boolean sAlive = false;
    public static boolean isAlive() { return sAlive; }

    /** v1.8.1：实例引用，供 QuickButtonService 在相机已打开时转发「双击=快门」 */
    private static volatile CameraActivity sInst;
    /** 双击电源键（相机已打开时）触发快门；须在 UI 线程执行 */
    public static void requestShutter() {
        final CameraActivity a = sInst;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                Log.d(TAG, "quick button shutter (camera alive)");
                a.onShutter();
            }
        });
    }

    private Camera cam;
    private SurfaceView surface;
    private FrameLayout root;
    private View shutterBtn;
    private View confirmArea;   // 确认层（图片 + 按钮）
    private boolean capturing = false;   // UI 忙（快门到确认页期间）
    private boolean inFlight = false;    // 相机捕获进行中（此窗口内绝不释放相机）
    /** v1.8.5：灭屏抢拍后自动点亮屏幕用（拍完直达确认页，不用再按一次电源键） */
    private PowerManager.WakeLock shotWake;
    private BroadcastReceiver screenOffReceiver;

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        sAlive = true;
        sInst = this;
        ChatStore.applyOrientationLock(this);   // v1.8.2：方向锁定
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        buildUi();
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        // 顶部返回：左上角大热区（方屏四角可见）
        TextView back = new TextView(this);
        back.setText("‹ 返回");
        back.setTextColor(0xCCFFFFFF);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(16), dp(8), dp(16), dp(8));
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        FrameLayout.LayoutParams bl =
                new FrameLayout.LayoutParams(dp(88), dp(40), Gravity.TOP | Gravity.LEFT);
        bl.leftMargin = dp(4);
        bl.topMargin = dp(4);
        root.addView(back, bl);

        // 快门提示
        TextView hint = new TextView(this);
        hint.setText("侧键或下方按钮拍照");
        hint.setTextColor(0x99FFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hint.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams hl =
                new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hl.bottomMargin = dp(78);
        root.addView(hint, hl);

        // 快门按钮：白色圆环（62dp 大热区，好按）
        shutterBtn = new View(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(0x33000000);
        ring.setStroke(dp(4), 0xFFFFFFFF);
        shutterBtn.setBackground(ring);
        shutterBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onShutter(); }
        });
        FrameLayout.LayoutParams sl =
                new FrameLayout.LayoutParams(dp(62), dp(62), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        sl.bottomMargin = dp(14);
        root.addView(shutterBtn, sl);

        setContentView(root);
    }

    // ---------------------------------------------------------------- 电源键快门

    /** v1.8.6：置系统属性 watch.camshutter（免 root）。
     *  本机 SELinux 为 Permissive，任何 uid 都能 setprop（实测 shell 无 su 可设成功），
     *  之前用 su 反而因 Magisk 未授权而静默失败。
     *  services.jar PhoneWindowManager 补丁读取它：=1 且屏亮时电源键不下发关屏逻辑，
     *  改为派发给前台 app → 本类 dispatchKeyEvent 层①接住当快门。
     *  相机不在前台时清 0，侧键恢复系统默认（关屏/亮屏 + 双击快捷）。 */
    private static void setShutterProp(String v) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            sp.getMethod("set", String.class, String.class)
                    .invoke(null, "watch.camshutter", v);
            return;
        } catch (Throwable ignore) { }   // 反射失败退回 exec
        try {
            Runtime.getRuntime().exec(new String[]{"setprop", "watch.camshutter", v});
        } catch (Exception ignore) { }   // 彻底失败退回层②抢拍
    }

    /** 层①：keycode 拦截。MTK 部分固件会把电源键下发到前台 app，直接当快门。
     *  所有按键均打日志，便于 adb logcat 实测侧键上报的键值。 */
    @Override public boolean dispatchKeyEvent(KeyEvent ev) {
        int kc = ev.getKeyCode();
        Log.d(TAG, "CameraActivity key: code=" + kc + " action=" + ev.getAction());
        if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
            if (kc == KeyEvent.KEYCODE_POWER || kc == KeyEvent.KEYCODE_WAKEUP
                    || kc == KeyEvent.KEYCODE_CAMERA || kc == KeyEvent.KEYCODE_FOCUS
                    || kc == KeyEvent.KEYCODE_HEADSETHOOK
                    || kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                // v1.8.8：电源键支持单击/双击快门可设置（防误触）；其他快门源保持单击
                if (kc == KeyEvent.KEYCODE_POWER
                        && ChatStore.getCamShutterClicks(this) == 2) {
                    clkCount++;
                    if (clkCount >= 2) {
                        clkH.removeCallbacks(clkReset);
                        clkCount = 0;
                        onShutter();
                    } else {
                        clkH.postDelayed(clkReset, 400L);   // 400ms 内按第二下才算双击
                    }
                    return true;
                }
                onShutter();
                return true;
            }
        }
        return super.dispatchKeyEvent(ev);
    }

    /** v1.8.8：双击快门计数 */
    private final Handler clkH = new Handler(Looper.getMainLooper());
    private int clkCount = 0;
    private final Runnable clkReset = new Runnable() {
        @Override public void run() { clkCount = 0; }
    };

    /** 层②：SCREEN_OFF 兜底。电源键关屏瞬间抢先拍照（抢在 onPause/surfaceDestroyed 释放相机前），
     *  拍完再按电源键亮屏即见确认页。 */
    private void registerScreenOff() {
        if (screenOffReceiver != null) return;
        screenOffReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                Log.d(TAG, "SCREEN_OFF in camera: capturing=" + capturing
                        + " inFlight=" + inFlight + " confirm=" + (confirmArea != null));
                if (cam == null || capturing || inFlight || confirmArea != null) return;
                capturing = true;
                inFlight = true;
                try {
                    cam.takePicture(null, null, jpegCb);   // 不做对焦，速度优先
                    Log.d(TAG, "screen-off shutter: takePicture ok");
                    // v1.8.5：拍到了就立刻点亮屏幕，省掉用户再按一次电源键
                    try {
                        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                        if (shotWake != null && shotWake.isHeld()) shotWake.release();
                        shotWake = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP, "WatchDS:camshot");
                        shotWake.acquire(8000L);
                    } catch (Exception ignore) { }
                } catch (Exception e) {
                    Log.d(TAG, "screen-off shutter failed: " + e);
                    capturing = false;
                    inFlight = false;
                }
            }
        };
        registerReceiver(screenOffReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    private void unregisterScreenOff() {
        if (screenOffReceiver != null) {
            try { unregisterReceiver(screenOffReceiver); } catch (Exception ignore) { }
            screenOffReceiver = null;
        }
    }

    // ---------------------------------------------------------------- 相机生命周期

    @Override public void surfaceCreated(SurfaceHolder h) {
        if (cam == null) {
            openCamera();
        } else {
            // 亮屏回来自建 surface：确认页则等重拍，预览态则重绑预览
            if (!inFlight && confirmArea == null) {
                try {
                    cam.setPreviewDisplay(h);
                    cam.startPreview();
                } catch (Exception ignore) { }
            }
        }
    }

    @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
        layoutPreview(w, hh);
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        // 捕获进行中绝不释放（电源键关屏拍照的窗口期）
        if (!inFlight) releaseCamera();
    }

    @Override protected void onResume() {
        super.onResume();
        registerScreenOff();
        setShutterProp("1");   // v1.8.2：相机在前台，侧键改派发为快门（不关屏）
        if (surface.getHolder().getSurface() != null
                && surface.getHolder().getSurface().isValid()) {
            if (cam == null) openCamera();
        }
    }

    @Override protected void onPause() {
        super.onPause();
        unregisterScreenOff();
        // v1.8.7：屏亮时离开前台（真实导航/被覆盖）才清标志；
        // 熄屏导致的 pause 保留 prop=1——唤醒后立即按侧键=快门，不受 resume 竞态影响
        // （之前 30 秒熄屏把 prop 清 0，用户唤醒后再按竞态丢键，测出"屏幕还是灭"）。
        // 安全性：services.jar 补丁已加 interactive + 前台窗口包名双重门控，
        // 残留的 prop=1 不会弄坏电源键的正常关屏/唤醒。
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null || pm.isInteractive()) setShutterProp("0");
        if (!inFlight) releaseCamera();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        sAlive = false;
        sInst = null;
        inFlight = false;
        clkH.removeCallbacks(clkReset);
        clkCount = 0;
        setShutterProp("0");
        releaseShotWake();
        releaseCamera();
    }

    /** v1.8.7：QuickButtonService 兜底——相机已死却残留 prop=1 时清掉。
     *  服务常驻且 START_STICKY：进程死亡被系统拉起后 onCreate 会调，
     *  每次亮/灭屏广播也会调，保证残留窗口极短 */
    static void clearShutterPropIfNotAlive() {
        if (!sAlive) setShutterProp("0");
    }

    private void openCamera() {
        if (cam != null) return;
        try {
            cam = Camera.open(0);   // 后置
        } catch (Exception e) {
            toast("无法打开相机");
            finish();
            return;
        }
        try {
            Camera.Parameters p = cam.getParameters();
            Camera.Size ps = bestSize(p.getSupportedPreviewSizes(), 640, 480);
            if (ps != null) p.setPreviewSize(ps.width, ps.height);
            Camera.Size cs = maxSize(p.getSupportedPictureSizes());   // 8MP 全开（3264x2448），清晰度优先
            if (cs != null) p.setPictureSize(cs.width, cs.height);
            p.setJpegQuality(95);
            List<String> fm = p.getSupportedFocusModes();
            if (fm != null) {
                if (fm.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (fm.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                }
            }
            // v1.8.4：防鬼影（本机 MTK 相机实测支持 sports/steadyphoto 场景、
            // iso-speed 手动档、50Hz 抗闪烁）。暗光下快门慢导致手抖重影/拖影，
            // 优先运动场景（高快门），不支持则手动拉 ISO 400；室内灯光条纹用 50Hz 抗闪。
            try {
                List<String> scenes = p.getSupportedSceneModes();
                if (scenes != null && scenes.contains("sports")) {
                    p.setSceneMode("sports");          // 快门优先，压手抖
                } else if (scenes != null && scenes.contains("steadyphoto")) {
                    p.setSceneMode("steadyphoto");     // 防抖模式
                } else {
                    p.set("iso-speed", "400");          // MTK 私有参数：手动 ISO
                }
                p.setAntibanding(Camera.Parameters.ANTIBANDING_50HZ);
            } catch (Exception ignore) { }
            cam.setParameters(p);
            cam.setDisplayOrientation(90);
            cam.setPreviewDisplay(surface.getHolder());
            cam.startPreview();
        } catch (Exception e) {
            toast("相机启动失败");
            releaseCamera();
            finish();
        }
    }

    private void releaseCamera() {
        if (cam != null) {
            try { cam.stopPreview(); } catch (Exception ignore) { }
            try { cam.release(); } catch (Exception ignore) { }
            cam = null;
        }
    }

    /** 直接选面积最大的尺寸（本机传感器 3264x2448=8MP，此前仅用 1600x1200） */
    private Camera.Size maxSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = sizes.get(0);
        for (Camera.Size s : sizes) {
            if (s.width * s.height > best.width * best.height) best = s;
        }
        return best;
    }

    /** 选择面积与比例最接近目标的尺寸 */
    private Camera.Size bestSize(List<Camera.Size> sizes, int tw, int th) {
        if (sizes == null || sizes.isEmpty()) return null;
        Camera.Size best = null;
        double bestScore = Double.MAX_VALUE;
        for (Camera.Size s : sizes) {
            double score = Math.abs(Math.log((s.width * (double) s.height) / (tw * (double) th)))
                    + Math.abs(s.width / (double) s.height - tw / (double) th);
            if (score < bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    /** setDisplayOrientation(90) 后，预览以竖屏方向铺满屏幕（center-crop） */
    private void layoutPreview(int cw, int ch) {
        if (cam == null || cw == 0 || ch == 0) return;
        Camera.Size ps;
        try { ps = cam.getParameters().getPreviewSize(); } catch (Exception e) { return; }
        if (ps == null) return;
        int dispW = ps.height, dispH = ps.width;   // 旋转 90° 后的显示尺寸
        float s = Math.max(cw / (float) dispW, ch / (float) dispH);
        int lw = Math.round(dispW * s), lh = Math.round(dispH * s);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        if (lp.width != lw || lp.height != lh) {
            lp.width = lw;
            lp.height = lh;
            surface.setLayoutParams(lp);
        }
    }

    // ---------------------------------------------------------------- 拍照

    private void onShutter() {
        if (cam == null || capturing || confirmArea != null) return;
        capturing = true;
        inFlight = true;
        try {
            cam.autoFocus(new Camera.AutoFocusCallback() {
                @Override public void onAutoFocus(boolean ok, Camera c) { snap(); }
            });
        } catch (Exception e) {
            snap();
        }
    }

    private void snap() {
        try {
            cam.takePicture(null, null, jpegCb);
        } catch (Exception e) {
            inFlight = false;
            capturing = false;
            toast("拍照失败");
        }
    }

    /** v1.8.5：释放抢拍后的亮屏锁（确认页已可见 / 处理失败时） */
    private void releaseShotWake() {
        try {
            if (shotWake != null && shotWake.isHeld()) shotWake.release();
        } catch (Exception ignore) { }
    }

    private final Camera.PictureCallback jpegCb = new Camera.PictureCallback() {
        @Override public void onPictureTaken(final byte[] data, Camera c) {
            inFlight = false;   // 数据已到手，此后允许释放相机
            try { c.stopPreview(); } catch (Exception ignore) { }
            new Thread(new Runnable() {
                @Override public void run() {
                    final Bitmap bmp = process(data);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            releaseShotWake();
                            if (bmp != null) showConfirm(bmp);
                            else {
                                toast("照片处理失败，请重拍");
                                capturing = false;
                                if (cam != null) {
                                    try { cam.startPreview(); } catch (Exception ignore) { }
                                }
                            }
                        }
                    });
                }
            }, "photo-process").start();
        }
    };

    /** 缩到最长边约 1280（识别清晰度翻倍；此前 640 导致文字识别模糊）、
     *  旋转 90°（后置横屏传感器 -> 竖屏），
     *  再水平翻转修正 MTK 传感器镜像缺陷（该模组拍出的文字左右反，
     *  不修正则识别/上传的图是"镜面字"），供识别与上传 */
    private Bitmap process(byte[] data) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 1280) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length, o2);
            if (b == null) return null;
            Matrix m = new Matrix();
            m.postRotate(90);
            m.postScale(-1, 1);   // MTK 镜像缺陷：水平翻正
            Bitmap rb = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (rb != b) b.recycle();
            return rb;
        } catch (Exception e) {
            return null;
        }
    }

    /** 确认层：预览图 + 重拍/识别（半宽大按钮，好按） */
    private void showConfirm(Bitmap bmp) {
        if (confirmArea != null) {   // 已有确认层（如电源键连拍场景），只换图
            ImageView iv = findImageView((LinearLayout) confirmArea);
            if (iv != null) iv.setImageBitmap(bmp);
            return;
        }
        shutterBtn.setVisibility(View.GONE);

        LinearLayout area = new LinearLayout(this);
        area.setOrientation(LinearLayout.VERTICAL);
        area.setGravity(Gravity.CENTER_HORIZONTAL);

        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bmp);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(14));
            }
        });
        iv.setClipToOutline(true);
        int side = Math.min(root.getWidth(), root.getHeight()) - dp(100);
        area.addView(iv, new LinearLayout.LayoutParams(side, side));

        // 两个半宽大按钮：重拍 | 识别
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rl =
                new LinearLayout.LayoutParams(-1, -2);
        rl.topMargin = dp(10);
        row.setLayoutParams(rl);

        TextView retake = bigBtn("重拍", 0x33FFFFFF, 0xFFE8EAF0, false);
        retake.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { retake(); }
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        row.addView(retake, rlp);

        TextView ok = bigBtn("识别", 0xFF4D6BFE, 0xFFFFFFFF, true);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirm(); }
        });
        LinearLayout.LayoutParams okl = new LinearLayout.LayoutParams(0, dp(48), 1f);
        okl.leftMargin = dp(8);
        row.addView(ok, okl);

        area.addView(row);
        confirmArea = area;
        FrameLayout.LayoutParams al =
                new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        root.addView(area, al);
    }

    /** 确认层大按钮 */
    private TextView bigBtn(String text, int bg, int fg, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTextColor(fg);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(24));
        t.setBackground(g);
        return t;
    }

    private void retake() {
        if (confirmArea != null) {
            root.removeView(confirmArea);
            confirmArea = null;
        }
        shutterBtn.setVisibility(View.VISIBLE);
        capturing = false;
        try {
            if (cam == null) {
                openCamera();
            } else {
                cam.setPreviewDisplay(surface.getHolder());   // 亮屏重建的 surface 需重绑
                cam.startPreview();
            }
        } catch (Exception e) {
            releaseCamera();
            openCamera();
            if (cam == null) toast("相机异常，请退出重进");
        }
    }

    private void confirm() {
        Bitmap bmp = null;
        if (confirmArea != null) {
            ImageView iv = findImageView((LinearLayout) confirmArea);
            if (iv != null && iv.getDrawable() != null) {
                bmp = ((android.graphics.drawable.BitmapDrawable) iv.getDrawable()).getBitmap();
            }
        }
        if (bmp == null) { retake(); return; }
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        // v1.9.0 提速：质量 90→78（1280px 下体积约降 35%，弱网上传明显变快，识别质量几乎无损）
        bmp.compress(Bitmap.CompressFormat.JPEG, 78, bo);
        ChatStore.pendingPhoto = bo.toByteArray();
        // v1.8.8 修「闪退」：双击侧键独立打开的相机没有父界面可返回，
        // 原来 setResult+finish 会直接掉回桌面（被用户当成闪退）。
        // 现在改为跳到聊天页（photo_ready → 弹提问选择层，与拍照按钮路径一致）
        if (getCallingActivity() == null) {
            clkH.removeCallbacks(clkReset);
            startActivity(new Intent(this, ChatActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("photo_ready", true));
            finish();
            return;
        }
        setResult(RESULT_OK);
        finish();
    }

    private ImageView findImageView(LinearLayout g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c instanceof ImageView) return (ImageView) c;
            if (c instanceof LinearLayout) {
                ImageView r = findImageView((LinearLayout) c);
                if (r != null) return r;
            }
        }
        return null;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
