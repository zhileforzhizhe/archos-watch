package com.watch.xiaozhi;

import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

/** 前台服务：承载 XzEngine 的完整生命周期（守卫/对话/WS 全在这里跑）。
 *  界面（XzActivity）只是观看窗口——被系统回收、熄屏、退出界面都不影响守卫，
 *  夜里睡着后进程不会被系统杀掉导致守卫静默失效。
 *  通知常驻通知栏（Android 7.1 无需通知通道）。 */
public class XzSvc extends Service {

    private static final String TAG = "WatchXZ";
    private static XzEngine engine;
    private static boolean userQuit = false;   // 用户从后台划掉 = 明确要求彻底退出

    static XzEngine engine() { return engine; }

    /** 本地绑定器：Activity 拿引擎引用、挂 UI。 */
    class LocalBinder extends Binder {
        XzEngine get() { return XzSvc.engine(); }
    }

    private final LocalBinder binder = new LocalBinder();

    @Override public void onCreate() {
        super.onCreate();
        if (engine == null) {
            engine = new XzEngine(this, null);   // UI 由 Activity 随后挂载
            android.util.Log.i(TAG, "前台服务启动，引擎就绪");
        }
        Notification n = new Notification.Builder(this)
                .setSmallIcon(R.drawable.ic)
                .setContentTitle("小智")
                .setContentText("守卫运行中")
                .setOngoing(true)
                .build();
        startForeground(1, n);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            // 用户明确打开 app：取消"已划掉"标记（重新点亮）
            userQuit = false;
            return START_STICKY;
        }
        // intent==null：系统粘性重启。用户已划掉 → 不自启，彻底退出
        if (userQuit) {
            android.util.Log.i(TAG, "用户已划掉应用，粘性重启被拒绝");
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;   // 进程被系统杀后自动重启服务（引擎重建），守卫不中断
    }

    /** 用户在最近任务里把应用划掉 = 明确要求退出：守卫、引擎、服务全部收尾。
     *  （普通返回/熄屏/切走都不触发这里，守卫持续运行） */
    @Override public void onTaskRemoved(Intent rootIntent) {
        android.util.Log.w(TAG, "用户从后台划掉应用 → 停止守卫，彻底退出");
        userQuit = true;
        if (engine != null) {
            engine.shutdown();
            engine = null;
        }
        stopForeground(true);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public void onDestroy() {
        if (engine != null) {
            engine.shutdown();
            engine = null;
            android.util.Log.i(TAG, "前台服务销毁，引擎已收尾");
        }
        stopForeground(true);
        super.onDestroy();
    }
}
