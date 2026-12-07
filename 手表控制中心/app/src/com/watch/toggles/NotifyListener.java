/*
 * 通知监听服务（WatchPanel 内置）。
 * 轻量环形缓冲（30 条），进程内与 PanelActivity 共享。
 */
package com.watch.toggles;

import android.app.PendingIntent;
import android.content.pm.PackageManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;

public class NotifyListener extends NotificationListenerService {

    static class Rec {
        final String pkg, app, title, text, time;
        final PendingIntent intent;
        Rec(String pkg, String app, String title, String text, String time, PendingIntent i) {
            this.pkg = pkg; this.app = app; this.title = title; this.text = text;
            this.time = time; this.intent = i;
        }
    }

    static final ArrayDeque<Rec> buf = new ArrayDeque<Rec>();
    static final int MAX = 30;
    static final Object lock = new Object();

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn.getNotification() == null) return;
        String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals("android")) return;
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

    @Override
    public void onListenerConnected() {
        synchronized (lock) { buf.clear(); }
    }

    static void clear() {
        synchronized (lock) { buf.clear(); }
    }

    static List<Rec> snapshot() {
        synchronized (lock) { return java.util.Arrays.asList(buf.toArray(new Rec[0])); }
    }
}
