/*
 * WatchNotify 通知列表页。
 * 顶部「通知 + 清空」，下方列表：app 名/时间（小灰行）+ 标题（白）+ 内容（浅灰）。
 * 点击条目用通知的 contentIntent 跳转源 app；未启用监听时给出引导。
 */
package com.watch.notify;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class NotifyActivity extends Activity {

    private ListView list;
    private TextView hint;
    private BaseAdapter adapter;

    private final Handler h = new Handler();
    /** 列表页可见时每 2s 轻刷新（新通知到达；不做常驻 receiver 省电） */
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (adapter != null) adapter.notifyDataSetChanged();
            h.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTheme(android.R.style.Theme_NoTitleBar);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101010);

        // 顶栏：标题 + 清空
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xff1c1c1c);
        TextView title = new TextView(this);
        title.setText("通知");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(16);
        title.setPadding(dp(10), dp(8), 0, dp(8));
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bar.addView(title, tp);
        TextView clear = new TextView(this);
        clear.setText("清空");
        clear.setTextColor(0xFF80CBC4);
        clear.setTextSize(14);
        clear.setPadding(dp(12), dp(8), dp(12), dp(8));
        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                NotifyListener.clear();
                if (adapter != null) adapter.notifyDataSetChanged();
                Toast.makeText(NotifyActivity.this, "已清空", Toast.LENGTH_SHORT).show();
            }
        });
        bar.addView(clear);
        root.addView(bar);

        // 未授权提示（可滚动）
        hint = new TextView(this);
        hint.setTextColor(0xFFB0BEC5);
        hint.setTextSize(13);
        hint.setPadding(dp(10), dp(10), dp(10), dp(10));

        list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0xff232323));
        list.setDividerHeight(1);

        root.addView(hint);
        root.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        rebuild();
        h.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(refresh);
    }

    /** 检查监听授权并（重）建列表 */
    private void rebuild() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        boolean on = enabled != null && enabled.contains(
                getPackageName() + "/" + NotifyListener.class.getName());

        if (!on) {
            hint.setVisibility(View.VISIBLE);
            hint.setText("通知监听未启用。\n手表恢复 adb 后电脑执行：\nsettings put secure enabled_notification_listeners "
                    + getPackageName() + "/" + NotifyListener.class.getName());
            list.setVisibility(View.GONE);
            adapter = null;
            return;
        }
        hint.setVisibility(View.GONE);
        list.setVisibility(View.VISIBLE);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
    }

    private class RowAdapter extends BaseAdapter {
        private List<NotifyListener.Rec> rows;

        private RowAdapter() { sync(); }
        private void sync() { rows = NotifyListener.snapshot(); }

        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int p) { return rows.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int p, View cv, android.view.ViewGroup parent) {
            if (cv == null) {
                LinearLayout row = new LinearLayout(parent.getContext());
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(10), dp(6), dp(10), dp(6));

                LinearLayout meta = new LinearLayout(parent.getContext());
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

                row.setTag(R.id.row_app, app);
                row.setTag(R.id.row_time, time);
                row.setTag(R.id.row_title, title);
                row.setTag(R.id.row_text, text);
                cv = row;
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
                    // 无 contentIntent：尝试直接打开对应 app
                    try {
                        Intent li = getPackageManager().getLaunchIntentForPackage(r.pkg);
                        if (li != null) {
                            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(li);
                        } else {
                            Toast.makeText(NotifyActivity.this, "无法打开 " + r.app,
                                    Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception e) {
                        Toast.makeText(NotifyActivity.this, "无法打开 " + r.app,
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
            return cv;
        }

        @Override public void notifyDataSetChanged() { sync(); super.notifyDataSetChanged(); }
    }

    private int dp(int d) {
        return (int) (getResources().getDisplayMetrics().density * d + 0.5f);
    }
}
