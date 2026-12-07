/*
 * WatchPanel —— 手表下拉面板（Archos teemo 240x240）
 * 从屏幕顶部下滑呼出（由 AssistBar 顶部感应条触发）。
 * 两页左右滑动切换：
 *   第 1 页 控制中心：WiFi / 蓝牙 / 勿扰 / 亮度
 *   第 2 页 通知中心：手表原生通知列表
 */
package com.watch.toggles;

import android.app.Activity;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.net.wifi.WifiManager;
import android.app.NotificationManager;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

public class PanelActivity extends Activity {

    private WifiManager wfm;
    private BluetoothAdapter bta;
    private NotificationManager nfm;

    private View pageToggles, pageNotify;
    private TextView tabT, tabN;
    private View vWifi, vBt, vDnd, vBright;

    private final int[] BRIGHT = {30, 80, 150, 255};
    private final String[] BLABEL = {"低", "中", "高", "最高"};

    private GestureDetector detector;
    private int page = 0;   // 0=控制中心 1=通知

    private final Handler h = new Handler();
    private final Runnable poll = new Runnable() {   // 开关异步生效，短轮询追状态
        @Override public void run() {
            paintToggles();
            if (adapter != null) adapter.notifyDataSetChanged();
            h.postDelayed(this, 700);
        }
    };

    private ListView list;
    private BaseAdapter adapter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTheme(android.R.style.Theme_NoTitleBar);

        wfm = (WifiManager) getSystemService(WIFI_SERVICE);
        bta = BluetoothAdapter.getDefaultAdapter();
        nfm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xdd000000);          // 半透明黑：面板感（下层 app 隐约可见）

        // ---- 顶栏：两页标签（点击也可切换） ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xff1a1a1a);
        tabT = mkTab("◉ 控制中心");
        tabN = mkTab("◔ 通知");
        LinearLayout.LayoutParams tp0 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(tabT, tp0);
        bar.addView(tabN, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        tabT.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchPage(0); }
        });
        tabN.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchPage(1); }
        });
        root.addView(bar);

        // ---- 双页内容区 ----
        FrameLayout pages = new FrameLayout(this);
        pageToggles = buildTogglesPage();
        pageNotify = buildNotifyPage();
        pages.addView(pageToggles, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pages.addView(pageNotify, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(pages, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        detector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent d, MotionEvent u, float vx, float vy) {
                float dx = u.getX() - d.getX();
                if (Math.abs(dx) > 36 && Math.abs(dx) > Math.abs(dy2(d, u))) {
                    switchPage(dx < 0 ? 1 : 0);       // 左滑→通知页 右滑→控制页
                    return true;
                }
                if (Math.abs(dy2(d, u)) > 60 && dy2(d, u) < 0) {
                    finish();                          // 上滑收起面板
                    return true;
                }
                return false;
            }
            private float dy2(MotionEvent d, MotionEvent u) { return u.getY() - d.getY(); }
        });
    }

    private TextView mkTab(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(0xFF78909C);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, 12, 0, 12);
        return t;
    }

    // ================================================================ 第 1 页：控制中心

    private View buildTogglesPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row1 = new LinearLayout(this);
        LinearLayout row2 = new LinearLayout(this);
        for (LinearLayout r : new LinearLayout[]{row1, row2}) {
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setPadding(6, 6, 6, 6);
            page.addView(r, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        vWifi = mk("WiFi", row1);
        vBt = mk("蓝牙", row1);
        vDnd = mk("勿扰", row2);
        vBright = mk("亮度", row2);

        vWifi.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { wfm.setWifiEnabled(!wfm.isWifiEnabled()); }
                catch (Exception e) { toast("WiFi 切换失败"); }
            }
        });
        vBt.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (bta == null) { toast("本机无蓝牙"); return; }
                try { if (bta.isEnabled()) bta.disable(); else bta.enable(); }
                catch (Exception e) { toast("蓝牙切换失败"); }
            }
        });
        vDnd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    if (nfm.isNotificationPolicyAccessGranted()) {
                        if (nfm.getCurrentInterruptionFilter()
                                != NotificationManager.INTERRUPTION_FILTER_ALL)
                            nfm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL);
                        else
                            nfm.setInterruptionFilter(
                                    NotificationManager.INTERRUPTION_FILTER_PRIORITY);
                    } else {
                        toast("首次使用请允许勿扰访问权限");
                        try { startActivity(new Intent(
                                android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); }
                        catch (Exception ignore) { }
                    }
                } catch (Exception e) { toast("勿扰切换失败"); }
            }
        });
        vBright.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    if (!Settings.System.canWrite(PanelActivity.this)) {
                        toast("首次使用请允许修改系统设置");
                        try { startActivity(new Intent(
                                android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS)); }
                        catch (Exception ignore) { }
                        return;
                    }
                    // 手动亮度模式（自动模式下写值无效）
                    Settings.System.putInt(getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS_MODE, 0);
                    int cur = Settings.System.getInt(getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS, 150);
                    int idx = 0;
                    for (int i = 0; i < BRIGHT.length; i++)
                        if (Math.abs(BRIGHT[i] - cur) < 10) idx = i;
                    int nv = BRIGHT[(idx + 1) % BRIGHT.length];
                    Settings.System.putInt(getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS, nv);
                    paintToggles();
                } catch (Exception e) { toast("亮度切换失败"); }
            }
        });
        return page;
    }

    /** 单个开关格 */
    private View mk(String name, LinearLayout parent) {
        FrameLayout cell = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(4, 4, 4, 4);
        cell.setLayoutParams(lp);

        TextView box = new TextView(this);
        box.setText(name);
        box.setTextColor(0xFF78909C);
        box.setTextSize(16);
        box.setGravity(Gravity.CENTER);
        box.setBackground(makeCellBg(false));
        cell.addView(box, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView dot = new TextView(this);
        dot.setText("●");
        dot.setTextSize(10);
        FrameLayout.LayoutParams dp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.RIGHT | Gravity.TOP);
        dp.rightMargin = dp.topMargin = 10;
        cell.addView(dot, dp);
        parent.addView(cell);
        return cell;
    }

    private android.graphics.drawable.GradientDrawable makeCellBg(boolean on) {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(18);
        g.setColor(on ? 0xFF004D55 : 0xFF141414);
        g.setStroke(2, on ? 0xFF26C6DA : 0xFF263238);
        return g;
    }

    private void paintToggles() {
        boolean w = wfm.isWifiEnabled();
        boolean b = bta != null && bta.isEnabled();
        boolean d = nfm.getCurrentInterruptionFilter()
                != NotificationManager.INTERRUPTION_FILTER_ALL;
        int lv = 0;
        try {
            int cur = Settings.System.getInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, 150);
            for (int i = 0; i < BRIGHT.length; i++)
                if (Math.abs(BRIGHT[i] - cur) < 10) lv = i;
        } catch (Exception ignore) { }
        paintOne(vWifi, w, w ? "WiFi\n已开" : "WiFi\n已关");
        paintOne(vBt, b, b ? "蓝牙\n已开" : "蓝牙\n已关");
        paintOne(vDnd, d, d ? "勿扰\n仅闹钟" : "勿扰\n已关");
        paintOne(vBright, true, "亮度\n" + BLABEL[lv]);
    }

    private void paintOne(View cell, boolean on, String label) {
        if (cell == null) return;
        TextView box = (TextView) ((ViewGroup) cell).getChildAt(0);
        TextView dot = (TextView) ((ViewGroup) cell).getChildAt(1);
        box.setText(label);
        box.setTextColor(on ? 0xFF26C6DA : 0xFF78909C);
        box.setBackground(makeCellBg(on));
        dot.setTextColor(on ? 0xFF26C6DA : 0xFF37474F);
    }

    // ================================================================ 第 2 页：通知

    private View buildNotifyPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        TextView hint = new TextView(this);
        hint.setText("通知");
        hint.setTextColor(0xFF78909C);
        hint.setTextSize(12);
        hint.setPadding(12, 4, 0, 4);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar2.addView(hint, hp);
        TextView clear = new TextView(this);
        clear.setText("清空");
        clear.setTextColor(0xFF80CBC4);
        clear.setTextSize(12);
        clear.setPadding(12, 4, 12, 4);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                NotifyListener.clear();
                if (adapter != null) adapter.notifyDataSetChanged();
                toast("已清空");
            }
        });
        bar2.addView(clear);
        page.addView(bar2);

        list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0xff232323));
        list.setDividerHeight(1);
        page.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return page;
    }

    private void rebuildNotify() {
        if (adapter == null) {
            adapter = new RowAdapter();
            list.setAdapter(adapter);
        }
        adapter.notifyDataSetChanged();
    }

    private class RowAdapter extends BaseAdapter {
        private java.util.List<NotifyListener.Rec> rows;
        RowAdapter() { sync(); }
        private void sync() { rows = NotifyListener.snapshot(); }

        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int p) { return rows.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int p, View cv, ViewGroup parent) {
            if (cv == null) {
                LinearLayout row = new LinearLayout(parent.getContext());
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(12, 8, 12, 8);

                LinearLayout meta = new LinearLayout(parent.getContext());
                meta.setOrientation(LinearLayout.HORIZONTAL);
                TextView app = new TextView(parent.getContext());
                app.setTextColor(0xFF80CBC4);
                app.setTextSize(11);
                LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                meta.addView(app, ap);
                TextView time = new TextView(parent.getContext());
                time.setTextColor(0xFF78909C);
                time.setTextSize(11);
                meta.addView(time);
                row.addView(meta);

                TextView title = new TextView(parent.getContext());
                title.setTextColor(0xFFFFFFFF);
                title.setTextSize(13);
                title.setSingleLine();
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(title);

                TextView text = new TextView(parent.getContext());
                text.setTextColor(0xFFB0BEC5);
                text.setTextSize(12);
                text.setMaxLines(3);
                text.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(text);

                cv = row;
                cv.setTag(R.id.row_app, app);
                cv.setTag(R.id.row_time, time);
                cv.setTag(R.id.row_title, title);
                cv.setTag(R.id.row_text, text);
            }
            final NotifyListener.Rec r = rows.get(p);
            ((TextView) cv.getTag(R.id.row_app)).setText(r.app);
            ((TextView) cv.getTag(R.id.row_time)).setText(r.time);
            ((TextView) cv.getTag(R.id.row_title)).setText(r.title);
            ((TextView) cv.getTag(R.id.row_text)).setText(r.text);
            cv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    PendingIntent pi = r.intent;
                    if (pi != null) {
                        try { pi.send(); return; } catch (PendingIntent.CanceledException e) { }
                    }
                    try {
                        Intent li = getPackageManager().getLaunchIntentForPackage(r.pkg);
                        if (li != null) { li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(li); }
                        else toast("无法打开 " + r.app);
                    } catch (Exception e) { toast("无法打开 " + r.app); }
                }
            });
            return cv;
        }

        @Override public void notifyDataSetChanged() { sync(); super.notifyDataSetChanged(); }
    }

    // ================================================================ 页切换 / 生命周期

    private void switchPage(int p) {
        page = p;
        pageToggles.setVisibility(p == 0 ? View.VISIBLE : View.GONE);
        pageNotify.setVisibility(p == 1 ? View.VISIBLE : View.GONE);
        tabT.setTextColor(p == 0 ? 0xFF26C6DA : 0xFF78909C);
        tabN.setTextColor(p == 1 ? 0xFF26C6DA : 0xFF78909C);
        if (p == 1) rebuildNotify();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return detector != null && detector.onTouchEvent(e);
    }

    @Override
    public void onBackPressed() {
        if (page == 1) { switchPage(0); return; }   // 通知页按返回先回控制页
        super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        switchPage(page);
        paintToggles();
        h.post(poll);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(poll);
    }
}
