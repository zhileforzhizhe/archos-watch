/*
 * ToggleActivity —— 悬浮球开关控制页（AssistBar v1.4）
 * 大按钮直观启停悬浮辅助点，适配 240x240 方屏。
 * 停用：发广播给 AssistService 执行 disableSelf()（API 24+）
 * 启用：写 secure 设置（需 WRITE_SECURE_SETTINGS，adb 一次性授权）
 */
package com.watch.assistbar;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class ToggleActivity extends Activity {

    static final String ACTION_DISABLE = "com.watch.assistbar.ACTION_DISABLE";
    static final ComponentName SVC =
            new ComponentName("com.watch.assistbar", "com.watch.assistbar.AssistService");

    private TextView status;
    private Button btn;

    private boolean isEnabled() {
        String s = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return s != null && s.contains(SVC.flattenToString());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xff101010);

        TextView title = new TextView(this);
        title.setText("悬浮辅助点");
        title.setTextSize(20);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(13);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, 10, 0, 26);
        root.addView(status);

        btn = new Button(this);
        btn.setTextSize(18);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(18);
        btn.setBackground(bg);
        btn.setPadding(52, 34, 52, 34);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        root.addView(btn);

        setContentView(root);
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean on = isEnabled();
        status.setText(on ? "当前状态：已启用" : "当前状态：已停用");
        status.setTextColor(on ? 0xff4caf50 : 0xff9e9e9e);
        btn.setText(on ? "停用悬浮球" : "启用悬浮球");
        ((GradientDrawable) btn.getBackground())
                .setColor(on ? 0xffc62828 : 0xff2e7d32);
        btn.setTextColor(Color.WHITE);
    }

    private void toggle() {
        if (isEnabled()) {
            Intent i = new Intent(ACTION_DISABLE);
            i.setPackage("com.watch.assistbar");
            sendBroadcast(i);
            Toast.makeText(this, "悬浮球已停用", Toast.LENGTH_SHORT).show();
        } else {
            enableService();
            Toast.makeText(this, "悬浮球已启用", Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    private void enableService() {
        try {
            String cur = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String flat = SVC.flattenToString();
            if (cur == null || cur.isEmpty()) cur = flat;
            else if (!cur.contains(flat)) cur = cur + ":" + flat;
            Settings.Secure.putString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, cur);
            Settings.Secure.putString(getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, "1");
        } catch (Exception e) {
            Toast.makeText(this, "启用失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}
