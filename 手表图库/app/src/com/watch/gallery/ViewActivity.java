/*
 * WatchGallery 全屏查看页：左右滑动翻页，单击退出。
 * 解码目标 720px（8MP 全解 32MB 必 OOM，本机 444MB），
 * EXIF orientation 旋转修正。
 */
package com.watch.gallery;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

public class ViewActivity extends Activity {

    private ImageView img;
    private TextView counter;
    private int index;
    private GestureDetector detector;   // 必须在 onCreate 初始化：构造期 this 尚未 attach，getResources() 会 NPE

    private void initDetector() {
        detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
                private static final int SWIPE = 40;   // 240 屏上 40px 即明确滑动

                @Override
                public boolean onFling(MotionEvent d, MotionEvent u, float vx, float vy) {
                    float dx = u.getX() - d.getX();
                    if (Math.abs(dx) > SWIPE && Math.abs(dx) > Math.abs(vy) / 2) {
                        // 新照片在前：往左滑 = 下一张（更新）
                        if (dx < 0) show(index + 1); else show(index - 1);
                        return true;
                    }
                    return false;
                }

                @Override
                public boolean onSingleTapConfirmed(MotionEvent e) {
                    finish();                          // 单击退出，回网格
                    return true;
                }
            });
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTheme(android.R.style.Theme_NoTitleBar);
        initDetector();

        img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        img.setBackgroundColor(0xff000000);

        counter = new TextView(this);
        counter.setTextColor(0xFFB0BEC5);
        counter.setTextSize(11);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT);
        int pd = (int) (getResources().getDisplayMetrics().density * 4 + 0.5f);
        counter.setPadding(pd, pd, pd, pd);

        FrameLayout root = new FrameLayout(this);
        root.addView(img, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(counter, clp);
        root.setBackgroundColor(0xff000000);
        setContentView(root);

        index = getIntent().getIntExtra("index", 0);
        show(index);
    }

    private void show(int i) {
        if (GalleryActivity.photos == null || GalleryActivity.photos.length == 0) {
            finish();
            return;
        }
        if (i < 0) i = 0;
        if (i > GalleryActivity.photos.length - 1) i = GalleryActivity.photos.length - 1;
        index = i;
        String path = GalleryActivity.photos[i].getAbsolutePath();
        Bitmap bm = GalleryActivity.decode(path, 720);
        if (bm == null) {
            counter.setText((i + 1) + "/" + GalleryActivity.photos.length + " 解码失败");
            return;
        }
        bm = rotateByExif(bm, path);
        img.setImageBitmap(bm);
        counter.setText((i + 1) + "/" + GalleryActivity.photos.length);
        // 看大图时保持常亮合理；退出后系统超时接管
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** EXIF orientation 旋转修正（拍照 app 若写入了方向标记） */
    private Bitmap rotateByExif(Bitmap src, String path) {
        try {
            ExifInterface ex = new ExifInterface(path);
            int o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
            int deg = 0;
            switch (o) {
                case ExifInterface.ORIENTATION_ROTATE_90:  deg = 90;  break;
                case ExifInterface.ORIENTATION_ROTATE_180: deg = 180; break;
                case ExifInterface.ORIENTATION_ROTATE_270: deg = 270; break;
                default: return src;
            }
            Matrix m = new Matrix();
            m.postRotate(deg);
            Bitmap r = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            if (r != src) src.recycle();
            return r;
        } catch (Throwable t) {
            return src;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return detector.onTouchEvent(e);
    }

    /** 返回键翻到上一张？不——直接退出，保持直觉 */
}
