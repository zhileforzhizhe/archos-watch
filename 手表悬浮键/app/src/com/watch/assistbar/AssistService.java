/*
 * AssistBar —— 手表轻量悬浮辅助点（Archos teemo 240x240）
 * 替代 net.eztool.backbutton（9.4MB）：仅保留手表刚需三功能
 *   单击   = 返回（GLOBAL_ACTION_BACK）
 *   双击   = 回桌面（GLOBAL_ACTION_HOME）
 *   长按   = 后台管理（GLOBAL_ACTION_RECENTS）
 *           （用户要求保留；曾因误触引发桌面 ANR 改过通知栏，现按用户要求恢复）
 *   拖动   = 移动位置（半透明不遮挡内容）
 * 实现方式：AccessibilityService + TYPE_ACCESSIBILITY_OVERLAY（免悬浮窗权限）
 */
package com.watch.assistbar;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

public class AssistService extends AccessibilityService {

    private WindowManager wm;
    private View dot;
    private WindowManager.LayoutParams lp;
    private GradientDrawable bg;

    /* v1.4：触摸区 64px、视觉圆点 44px —— 好按又不挡内容 */
    private static final int TOUCH = 64;
    private static final int VIS = 44;
    private static final int INSET = (TOUCH - VIS) / 2;

    private float downX, downY;
    private boolean moved, longFired, waitingSingle, isDouble;
    private int downLpX, downLpY;
    private InsetDrawable inset;

    private final Runnable singleTap = new Runnable() {
        @Override public void run() {
            waitingSingle = false;
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
    };
    private final Runnable longPress = new Runnable() {
        @Override public void run() {
            longFired = true;
            performGlobalAction(GLOBAL_ACTION_RECENTS);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x99FFFFFF);   // 半透明白芯（深色背景可见）
        bg.setStroke(3, 0x99000000);   // 深色描边（纯白背景上靠边可见）

        dot = new FrameLayout(this);
        /* v1.4：窗口 56px（大触摸区），可见圆点 44px（inset 10px） */
        inset = new InsetDrawable(bg, INSET, INSET, INSET, INSET);
        dot.setBackground(inset);

        lp = new WindowManager.LayoutParams();
        lp.width = TOUCH;   // 240 方屏：64px 触摸区（视觉 44px 圆点），好按
        lp.height = TOUCH;
        lp.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = 192;   // 初始右下区域（避开底部 17px 触摸死区）
        lp.y = 148;

        dot.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        downLpX = lp.x;
                        downLpY = lp.y;
                        moved = false;
                        longFired = false;
                        bg.setColor(Color.WHITE);   // 触摸反馈：变实
                        bg.setStroke(3, 0xFF000000);
                        dot.setBackground(inset);
                        if (waitingSingle) {   // 双击
                            dot.removeCallbacks(singleTap);
                            waitingSingle = false;
                            isDouble = true;
                        }
                        dot.postDelayed(longPress, 500);
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                        if (Math.abs(dx) > 10 || Math.abs(dy) > 10) {
                            moved = true;
                            dot.removeCallbacks(longPress);
                            lp.x = downLpX + (int) dx;
                            lp.y = downLpY + (int) dy;
                            try { wm.updateViewLayout(dot, lp); } catch (Exception ignore) { }
                        }
                        return true;

                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dot.removeCallbacks(longPress);
                        bg.setColor(0x99FFFFFF);
                        bg.setStroke(3, 0x99000000);
                        dot.setBackground(inset);
                        if (moved || longFired) { isDouble = false; return true; }
                        if (isDouble) {
                            isDouble = false;
                            performGlobalAction(GLOBAL_ACTION_HOME);
                        } else {
                            waitingSingle = true;
                            dot.postDelayed(singleTap, 260);
                        }
                        return true;
                }
                return false;
            }
        });

        try {
            wm.addView(dot, lp);
        } catch (Exception ex) {
            android.util.Log.e("AssistBar", "overlay addView fail", ex);
        }

        /* v1.4：接收 ToggleActivity 的停用广播 */
        try {
            registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (ToggleActivity.ACTION_DISABLE.equals(i.getAction())) {
                        disableSelf();
                    }
                }
            }, new IntentFilter(ToggleActivity.ACTION_DISABLE));
        } catch (Exception ignore) { }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (wm != null && dot != null) {
            try { wm.removeView(dot); } catch (Exception ignore) { }
        }
    }

    @Override
    public void onAccessibilityEvent(android.view.accessibility.AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }
}
