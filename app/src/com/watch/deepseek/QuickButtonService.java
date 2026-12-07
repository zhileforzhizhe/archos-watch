package com.watch.deepseek;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/** 快捷按钮：常驻监听电源键引发的灭屏/亮屏事件，计数连击。
 *  电源键单击会切换屏幕状态，所以只有偶数次连击有意义（结束态屏幕回到原状态）。
 *  停止连击 500ms 后按事件总数判定：2 / 4 / 6 次 → 触发设置里对应档位配置的功能。
 *  v1.9.3：必须快速连击——两次按键间隔超过 350ms 计数清零（与屏幕三连击 300ms
 *  的防误触策略一致），慢慢按不再被识别成连击，只有真正的快速连按才触发。 */
public class QuickButtonService extends Service {

    private static final String TAG = "WatchDS";
    private static final long QUIET_MS = 500L;
    /** v1.9.3：相邻两次按键的最大间隔，超过即视为新一轮从零开始 */
    private static final long GAP_MS = 350L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver receiver;
    private PowerManager.WakeLock wakeLock;

    private int count = 0;
    private long lastEventAt = 0L;

    /** 静默期结束，按累计事件数判定连击档位 */
    private final Runnable judge = new Runnable() {
        @Override public void run() {
            int n = count;
            count = 0;
            Context c = getApplicationContext();
            // v1.9.0 语义重划：相机界面打开时，侧键完全交给快门路径
            // （CameraActivity.dispatchKeyEvent 按设置的单/双击快门处理；
            //  services 补丁此时放行电源键不灭屏，正常情况下根本不会产生
            //  灭屏/亮屏广播，此处 isAlive 判断是补丁失效时的兜底防误触发）
            if (CameraActivity.isAlive()) return;
            // v1.8.9：单击（n==1）也可自定义（默认"无"=正常关屏不动）；
            // 配了动作时先唤醒再触发（单击后屏幕是灭的）
            if (n == 1) {
                String a = ChatStore.getQuickAction(c, 1);
                if (!ChatStore.QB_NONE.equals(a)) trigger(a);
                return;
            }
            if (n % 2 != 0) return;   // 奇数（3、5…）：屏幕停在反状态，用户误触或半途而废，忽略
            if (n == 2) trigger(ChatStore.getQuickAction(c, 2));
            else if (n == 4) trigger(ChatStore.getQuickAction(c, 4));
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        // v1.8.7：服务启动兜底清残留（进程死亡重启路径）
        CameraActivity.clearShutterPropIfNotAlive();
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String a = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(a) || Intent.ACTION_SCREEN_ON.equals(a)) {
                    // v1.8.7：每次屏幕事件兜底清残留
                    CameraActivity.clearShutterPropIfNotAlive();
                    // v1.9.3：间隔超 350ms 清零——必须快速连击才累计，慢按不识别
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - lastEventAt > GAP_MS) count = 0;
                    lastEventAt = now;
                    count++;
                    handler.removeCallbacks(judge);
                    handler.postDelayed(judge, QUIET_MS);
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(receiver, f);
        Log.d(TAG, "QuickButtonService started");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (receiver != null) {
            try { unregisterReceiver(receiver); } catch (Exception ignore) { }
            receiver = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    /** 从灭屏状态开始连击时，结束态屏幕是灭的：先点亮屏幕再触发，否则开了界面也看不见 */
    private void wakeIfNeeded() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm.isInteractive()) return;
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP, "WatchDS:qb");
            wakeLock.acquire(5000L);
        } catch (Exception ignore) { }
    }

    private void trigger(String action) {
        if (action == null) return;
        Context c = getApplicationContext();
        if (ChatStore.QB_CAMERA.equals(action)) {
            // v1.9.0：相机已打开时不再代触发快门——快门完全由
            // CameraActivity.dispatchKeyEvent（相机侧键快门设置：单击/双击）负责，
            // 此处只负责从外部唤起相机
            if (CameraActivity.isAlive()) return;
            Log.d(TAG, "quick button trigger: camera");
            wakeIfNeeded();
            startActivity(new Intent(c, CameraActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } else {
            Log.d(TAG, "quick button trigger: " + action);
            wakeIfNeeded();
            if (ChatStore.QB_VOICE.equals(action)) {
                // CLEAR_TOP：ChatActivity 是 singleTask 根 activity，
                // 若相机/设置压在其上，须清掉并走 onNewIntent，否则只见任务被带前台
                startActivity(new Intent(c, ChatActivity.class)
                        .putExtra("auto_voice", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            } else if (ChatStore.QB_SETTINGS.equals(action)) {
                startActivity(new Intent(c, SettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        }
    }
}
