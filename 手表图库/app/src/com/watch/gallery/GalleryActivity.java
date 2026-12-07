/*
 * WatchGallery —— 手表图库（Archos teemo 240x240）
 * 扫描 DCIM/Camera（WearCam 拍摄目录），2 列缩略图网格，
 * 点击进入全屏查看（左右滑动翻页）。
 * inSampleSize 解码，8MP 图绝不整解（防 OOM：全解 32MB，本机共 444MB）。
 */
package com.watch.gallery;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Environment;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.Toast;

import java.io.File;
import java.util.Arrays;
import java.util.Comparator;

public class GalleryActivity extends Activity {

    /** 拍摄照片列表（新→旧），供 ViewActivity 静态引用 */
    static File[] photos;

    private LruCache<String, Bitmap> thumbCache;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTheme(android.R.style.Theme_NoTitleBar);

        // 权限自检（targetSdk 25 运行时权限；正常由 pm grant 预授权）
        if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
            return;
        }
        setupUI();
    }

    @Override
    public void onRequestPermissionsResult(int rq, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            setupUI();
        } else {
            Toast.makeText(this, "需要存储权限才能查看照片", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void setupUI() {
        File dir = new File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "Camera");
        File[] list = null;
        if (dir.isDirectory()) {
            list = dir.listFiles(new java.io.FileFilter() {
                @Override public boolean accept(File f) {
                    String n = f.getName().toLowerCase();
                    return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png");
                }
            });
        }
        if (list == null || list.length == 0) {
            photos = new File[0];
            Toast.makeText(this, "DCIM/Camera 暂无照片\n用相机拍一张试试", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Arrays.sort(list, new Comparator<File>() {
            @Override public int compare(File a, File c) {
                return Long.compare(c.lastModified(), a.lastModified()); // 新→旧
            }
        });
        photos = list;

        thumbCache = new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 1024 / 8)) {
            @Override protected int sizeOf(String k, Bitmap v) { return v.getByteCount() / 1024; }
        };

        GridView gv = new GridView(this);
        gv.setNumColumns(2);                       // 240 方屏：2 列，每格 120px
        gv.setHorizontalSpacing(4);
        gv.setVerticalSpacing(4);
        gv.setPadding(4, 4, 4, 4);
        gv.setBackgroundColor(0xff000000);
        gv.setAdapter(new ThumbAdapter());
        gv.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                startActivity(new Intent(GalleryActivity.this, ViewActivity.class)
                        .putExtra("index", pos));
            }
        });
        setContentView(gv);
    }

    private class ThumbAdapter extends BaseAdapter {
        @Override public int getCount() { return photos.length; }
        @Override public Object getItem(int pos) { return photos[pos]; }
        @Override public long getItemId(int pos) { return pos; }

        @Override
        public View getView(int pos, View cv, ViewGroup parent) {
            ImageView iv = (ImageView) cv;
            if (iv == null) {
                iv = new ImageView(parent.getContext());
                iv.setLayoutParams(new GridView.LayoutParams(116, 116));
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            }
            String path = photos[pos].getAbsolutePath();
            Bitmap bm = thumbCache.get(path);
            if (bm == null) {
                bm = decode(path, 120);            // 缩略图 ~120px，防 OOM
                if (bm != null) thumbCache.put(path, bm);
            }
            iv.setImageBitmap(bm);
            return iv;
        }
    }

    /** inSampleSize 解码到目标边长（最长边 >= target 即止，绝不整解 8MP） */
    static Bitmap decode(String path, int target) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            if (o.outWidth <= 0) return null;
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= target) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, o2);
        } catch (Throwable t) {                    // OOM 等，单图失败不崩整个 app
            return null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (thumbCache != null) thumbCache.evictAll();
        // photos 静态引用保留（ViewActivity 在用；本 app 进程退出即随进程回收）
    }
}
