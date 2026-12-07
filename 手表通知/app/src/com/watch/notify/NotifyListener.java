/*
 * WatchNotify —— 手表通知中心（Archos teemo 240x240）
 * NotificationListenerService 收通知存轻量内存环形缓冲，
 * NotifyActivity 列表查看。替代 240 方屏上难用的手机式下拉通知面板。
 *
 * 内存设计：不保留 StatusBarNotification（含 remoteViews 很重），
 * 只提取字符串 + PendingIntent，每条 ~500B，上限 30 条 ≈ 15KB。
 */
package com.watch.notify;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;

public class NotifyListener extends NotificationListenerService {

    /** 轻量通知记录（跨进程边界只在进程内传递，静态共享给 Activity） */
    static class Rec {
        final String pkg, app, title, text, time;
        final PendingIntent intent;
        Rec(String pkg, String app, String title, String text, String time, PendingIntent i) {
            this.pkg = pkg; this.app = app; this.title = title; this.text = text;
            this.time = time; this.intent = i;
        }
    }

    /** 新通知在前，上限 30 条 */
    static final ArrayDeque<Rec> buf = new ArrayDeque<Rec>();
    static final int MAX = 30;
    static final Object lock = new Object();

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        // 过滤：空通知；持久前台服务通知（媒体播放类）也保留，用户可自行清
        if (sbn.getNotification() == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals("android")) return;      // 系统自身通知无意义
        try {
            android.os.Bundle ex = sbn.getNotification().extras;
            CharSequence t = ex.getCharSequence(android.app.Notification.EXTRA_TITLE);
            CharSequence b = ex.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT);
            if (b == null || b.length() == 0)
                b = ex.getCharSequence(android.app.Notification.EXTRA_TEXT);
            if ((t == null || t.length() == 0) && (b == null || b.length() == 0)) return;

            String app;
            try {
                PackageManager pm = getPackageManager();
                app = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (Exception e) { app = pkg; }

            synchronized (lock) {
                buf.addFirst(new Rec(pkg, app,
                        t == null ? "" : t.toString(),
                        b == null ? "" : b.toString(),
                        new SimpleDateFormat("HH:mm", java.util.Locale.US)
                                .format(new Date(sbn.getPostTime())),
                        sbn.getNotification().contentIntent));
                while (buf.size() > MAX) buf.removeLast();
            }
        } catch (Throwable ignore) { }
    }

    /** 服务重连时清掉历史状态，从头收 */
    @Override
    public void onListenerConnected() {
        synchronized (lock) { buf.clear(); }
    }

    /** Activity 侧「清空」按钮 */
    static void clear() {
        synchronized (lock) { buf.clear(); }
    }

    static List<Rec> snapshot() {
        synchronized (lock) { return java.util.Arrays.asList(buf.toArray(new Rec[0])); }
    }
}
