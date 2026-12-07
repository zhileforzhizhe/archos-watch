/*
 * WatchClock —— 手表大数字时钟（Archos teemo 240x240 OLED）
 * 纯黑背景（OLED 防烧屏省电）、nosensor 锁方向、
 * 大号 HH:MM + 秒 + 日期星期 + 电量，一目了然。
 */
package com.watch.clock;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class ClockActivity extends Activity {

    private TextView time, sec, date, batt;
    private final Handler h = new Handler();
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            update();
            h.postDelayed(this, 1000);
        }
    };
    private final BroadcastReceiver battRecv = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            updateBattery(i);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        // 时钟界面保持常亮合理（用户主动看时间），退出后系统 60s 超时接管
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setTheme(android.R.style.Theme_NoTitleBar);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xff000000);

        // HH:MM 特大号
        time = new TextView(this);
        time.setTextColor(0xFFFFFFFF);
        time.setTextSize(64);
        time.setTypeface(android.graphics.Typeface.create("sans-serif-light",
                android.graphics.Typeface.NORMAL));
        time.setGravity(Gravity.CENTER);
        root.addView(time);

        // 秒（小一号，右下角跟随）
        LinearLayout secRow = new LinearLayout(this);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        secRow.setGravity(Gravity.CENTER_HORIZONTAL);
        sec = new TextView(this);
        sec.setTextColor(0xFF9FA8DA);
        sec.setTextSize(20);
        sec.setPadding(0, 0, 0, 10);
        secRow.addView(sec);
        root.addView(secRow);

        // 日期星期
        date = new TextView(this);
        date.setTextColor(0xFFB0BEC5);
        date.setTextSize(15);
        date.setGravity(Gravity.CENTER);
        root.addView(date);

        // 电量（底部）
        batt = new TextView(this);
        batt.setTextColor(0xFF80CBC4);
        batt.setTextSize(12);
        batt.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        FrameLayout wrap = new FrameLayout(this);
        wrap.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wrap.addView(batt, blp);
        wrap.setBackgroundColor(0xff000000);

        setContentView(wrap);
    }

    @Override
    protected void onResume() {
        super.onResume();
        h.post(tick);
        registerReceiver(battRecv,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(tick);
        try { unregisterReceiver(battRecv); } catch (Exception ignore) { }
    }

    private String lastTime = "", lastSec = "", lastDate = "";

    private void update() {
        Date now = new Date();
        // 高频刷新（每秒）只更新有变化的控件，省电
        String t = new SimpleDateFormat("HH:mm", Locale.US).format(now);
        if (!t.equals(lastTime)) { time.setText(t); lastTime = t; }
        String s = new SimpleDateFormat("ss", Locale.US).format(now);
        if (!s.equals(lastSec)) { sec.setText(s); lastSec = s; }
        String d = new SimpleDateFormat("M月d日 EEEE", Locale.CHINA).format(now);
        if (!d.equals(lastDate)) { date.setText(d); lastDate = d; }
    }

    private void updateBattery(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        if (level < 0) return;
        int pct = level * 100 / scale;
        String s = "电量 " + pct + "%";
        if (status == BatteryManager.BATTERY_STATUS_CHARGING) s += " 充电中";
        batt.setText(s);
    }
}
