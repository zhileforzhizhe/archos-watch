package com.watch.xiaozhi;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** 手表小智主界面：全屏黑底 + 灵动大眼睛 + 底部字幕 + 点屏说话。
 *  交互：点屏幕一下 = 开始说话（服务器自动断句）/ 再点 = 提前收句 /
 *  它说话时点 = 打断进入新一轮。首次接入显示激活码（xiaozhi.me 绑定）。 */
public class XzActivity extends Activity implements XzEngine.Ui {

    private EyesView eyes;
    private int screenW = 240;   // 屏宽（onCreate 里量，字幕底板限宽用）
    private TextView status;      // 顶部状态字
    private LinearLayout bottom;  // 底部对话字幕容器（两行）
    private TextView userLine;    // 你说的话（蓝灰）
    private TextView aiLine;      // 小智说的话（亮白）
    private TextView activateBox; // 激活码大字
    private XzEngine engine;
    private android.content.ServiceConnection conn;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels;

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(4, 6, 10));

        eyes = new EyesView(this);
        root.addView(eyes, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setTextColor(0xFFA9B8CE);
        status.setTextSize(14);
        status.setGravity(Gravity.CENTER_HORIZONTAL);
        status.setPadding(0, dp(9), 0, 0);
        root.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(28), Gravity.TOP));

        // 底部对话字幕：两行分离、左对齐、说话人用颜色区分（排版清晰）
        // 黑白反转 = 反转范围就是"文字所占的矩形"本身：无圆角、无内边距、
        // 不含行距和字体额外空隙——背景边缘紧贴文字
        bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(8), 0, dp(8), dp(8));

        userLine = new TextView(this);
        userLine.setTextColor(0xFF3B4759);               // 用户行：深蓝灰字
        userLine.setTextSize(14);
        userLine.setMaxLines(2);
        userLine.setEllipsize(TextUtils.TruncateAt.END);
        userLine.setMaxWidth(screenW - dp(30));          // 底板不顶到屏幕边
        userLine.setIncludeFontPadding(false);           // 去掉字体上下额外空隙
        userLine.setLineSpacing(0, 1f);                  // 不加行距，背景紧贴字
        userLine.setPadding(0, 0, 0, 0);                 // 无内边距：背景=文字矩形
        userLine.setBackgroundColor(0xFFD9DFEA);         // 用户底板：浅灰蓝

        aiLine = new TextView(this);
        aiLine.setTextColor(0xFF141922);                 // 小智行：近黑字
        aiLine.setTextSize(14);
        aiLine.setMaxLines(3);
        aiLine.setEllipsize(TextUtils.TruncateAt.END);
        aiLine.setMaxWidth(screenW - dp(30));
        aiLine.setIncludeFontPadding(false);
        aiLine.setLineSpacing(0, 1f);
        aiLine.setPadding(0, 0, 0, 0);
        aiLine.setBackgroundColor(0xFFF4F6FA);           // 小智底板：白

        LinearLayout.LayoutParams lp0 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp0.bottomMargin = dp(2);                        // 两行文字矩形间细缝
        bottom.addView(userLine, lp0);
        bottom.addView(aiLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(bottom, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START));
        updateCard();                                     // 初始无字幕 → 底板收起

        activateBox = new TextView(this);
        activateBox.setTextColor(0xFFFFD36E);
        activateBox.setTextSize(15);
        activateBox.setGravity(Gravity.CENTER);
        activateBox.setLineSpacing(dp(4), 1f);
        activateBox.setPadding(dp(10), 0, dp(10), 0);
        activateBox.setVisibility(View.GONE);
        root.addView(activateBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

        setContentView(root);

        // 熄屏 → 表情动画全停（零计算）；亮屏 → 恢复
        android.content.IntentFilter sf = new android.content.IntentFilter();
        sf.addAction(android.content.Intent.ACTION_SCREEN_OFF);
        sf.addAction(android.content.Intent.ACTION_SCREEN_ON);
        registerReceiver(screenRcv, sf);

        // 整屏点击 = 说话/打断
        root.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (engine != null) engine.tap(); }
        });

        // 屏幕中央快速连点 5 下 → 葫芦守卫（离线呼噜守卫）开关。
        // 防误触：必须落在中央圆域（半径 20% 屏宽）、且相邻两下间隔 ≤650ms；
        // 凑不够 5 下的中央单点仍=说话（延迟 700ms 判定），中央以外点击不受影响。
        root.setOnTouchListener(new View.OnTouchListener() {
            int taps = 0;
            long lastTapAt = 0;
            final Runnable pendingTalk = new Runnable() {
                @Override public void run() { if (engine != null) engine.tap(); }
            };
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                if (e.getAction() != android.view.MotionEvent.ACTION_DOWN) return false;
                int r = Math.min(v.getWidth(), v.getHeight()) / 5;   // 中央圆域半径
                int dx = (int) e.getX() - v.getWidth() / 2;
                int dy = (int) e.getY() - v.getHeight() / 2;
                if (dx * dx + dy * dy > r * r) {           // 中央外：不拦，走原点击说话
                    taps = 0;
                    v.removeCallbacks(pendingTalk);
                    return false;
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastTapAt > 650) taps = 0;        // 间隔太久 → 重新数
                lastTapAt = now;
                taps++;
                if (taps >= 5) {                            // 5 连点凑齐 → 开关葫芦守卫
                    taps = 0;
                    v.removeCallbacks(pendingTalk);
                    if (engine != null) engine.setHuluGuard(!engine.huluGuardOn());
                } else if (taps == 1) {
                    v.postDelayed(pendingTalk, 700);        // 可能只是单点说话：先等一等
                } else {
                    v.removeCallbacks(pendingTalk);         // 连点中：取消单点说话
                }
                return true;                                // 中央点击吃掉，不触发 onClick
            }
        });

        // 引擎在前台服务里跑（界面被回收守卫也不死）：启动 + 绑定
        Intent si = new Intent(this, XzSvc.class);
        startService(si);
        conn = new android.content.ServiceConnection() {
            @Override public void onServiceConnected(android.content.ComponentName name,
                                                     android.os.IBinder service) {
                engine = ((XzSvc.LocalBinder) service).get();
                engine.attachUi(XzActivity.this);   // 挂上 UI 并刷新当前状态
            }
            @Override public void onServiceDisconnected(android.content.ComponentName name) {
                engine = null;
            }
        };
        bindService(si, conn, BIND_AUTO_CREATE);

        // adb 测试钩子：am start -n com.watch.xiaozhi/.XzActivity -a <action>
        // （引擎在服务里异步就绪，whenEngine 等它连上再执行）
        handleTestAction(getIntent());
    }

    /** activity 已在前台时再次 am start 也能送达测试钩子。 */
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleTestAction(intent);
    }

    private void handleTestAction(Intent it) {
        String act = it != null ? it.getAction() : null;
        if ("com.watch.xiaozhi.TEST_WAKE".equals(act)) {
            whenEngine(new Runnable() {
                @Override public void run() { engine.testWake(); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_GUARD_ON".equals(act)) {
            whenEngine(new Runnable() {
                @Override public void run() { engine.testGuardOn(); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_TIMER".equals(act)) {
            // 快速验证定时：10 秒后到点叫醒
            whenEngine(new Runnable() {
                @Override public void run() { engine.setTimer(10, "测试定时"); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_SNORE".equals(act)) {
            whenEngine(new Runnable() {
                @Override public void run() { engine.testPlaySnore(); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_HULU".equals(act)) {
            // 葫芦守卫（离线呼噜守卫）开关：模拟屏幕中央 5 连点
            whenEngine(new Runnable() {
                @Override public void run() { engine.setHuluGuard(!engine.huluGuardOn()); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_ALL".equals(act)) {
            // 一键自测：开守卫 → 3 秒后放呼噜声 → 守卫检测 → 云端叫醒
            whenEngine(new Runnable() {
                @Override public void run() { engine.testGuardOn(); }
            }, 1500);
            whenEngine(new Runnable() {
                @Override public void run() { engine.testPlaySnore(); }
            }, 4500);
        } else if ("com.watch.xiaozhi.TEST_DETECT".equals(act)) {
            // 文件直灌检测器：验证算法本身（不经喇叭/麦克风，排除声学失真）
            whenEngine(new Runnable() {
                @Override public void run() { engine.testFileDetect(); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_RECORD".equals(act)) {
            // 麦克风诊断：录 60 秒原始音频到 /sdcard/xz_guard_dump.pcm 并打特征日志
            whenEngine(new Runnable() {
                @Override public void run() { engine.testRecordMic(); }
            }, 1500);
        } else if ("com.watch.xiaozhi.TEST_YAMNET".equals(act)) {
            // YAMNet 神经网络分类测试：对 /sdcard/xz_snore.wav 逐窗分类
            whenEngine(new Runnable() {
                @Override public void run() { engine.testYamnet(); }
            }, 1500);
        }

        // 权限（录音 + 相机；相机给 take_photo 工具用）
        requestPermissions(new String[]{
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.CAMERA}, 1);
    }

    /** 等引擎（前台服务）就绪后执行；最多等 20 秒。 */
    private void whenEngine(final Runnable r, long delayMs) {
        status.postDelayed(new Runnable() {
            @Override public void run() {
                if (engine != null) r.run();
                else if (SystemClockNow() < deadline) status.postDelayed(this, 400);
            }
            private long deadline = SystemClockNow() + 20_000L;
        }, delayMs);
    }

    private static long SystemClockNow() { return android.os.SystemClock.elapsedRealtime(); }

    @Override protected void onDestroy() {
        tickH.removeCallbacks(timerTick);
        try { unregisterReceiver(screenRcv); } catch (Exception ignore) { }
        if (engine != null) engine.detachUi();   // 只摘 UI，引擎（守卫）在前台服务里继续跑
        if (conn != null) {
            try { unbindService(conn); } catch (Exception ignore) { }
            conn = null;
        }
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        // 返回 = 收起到后台（任务还在，守卫继续跑；后台列表里划掉才是彻底退出）
        if (engine != null && engine.snoreGuardOn()) {
            Toast.makeText(this, "守卫继续后台守呼噜，划掉后台即退出", Toast.LENGTH_SHORT).show();
            moveTaskToBack(true);
        } else {
            stopService(new Intent(this, XzSvc.class));
            finish();
        }
    }

    private final android.content.BroadcastReceiver screenRcv =
            new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context c, Intent i) {
                    if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                        eyes.setPaused(true);    // 熄屏：不排帧、不重绘，守卫照跑
                    } else if (Intent.ACTION_SCREEN_ON.equals(i.getAction())) {
                        eyes.setPaused(false);   // 亮屏：动画恢复
                    }
                }
            };

    private int dp(int d) {
        return Math.round(d * getResources().getDisplayMetrics().density);
    }

    // ================================================================ Ui 回调（主线程）

    @Override public void onState(int state) {
        if (state != XzEngine.ST_ACTIVATING) activateBox.setVisibility(View.GONE);
        boolean guard = engine != null && engine.snoreGuardOn();
        eyes.setGuard(guard);   // 守卫开关 → 专属睡姿/瞄一眼待机动画
        switch (state) {
            case XzEngine.ST_CONNECTING:  status.setText("正在连接"); break;
            case XzEngine.ST_ACTIVATING:  status.setText("等待激活"); break;
            case XzEngine.ST_LISTENING:   status.setText("在听你说"); break;
            case XzEngine.ST_THINKING:    status.setText("我在想"); break;
            case XzEngine.ST_SPEAKING:    status.setText("正在说"); break;
            default:
                refreshIdleStatus(guard);
                break;
        }
        uiState = state;
        eyes.setState(state);
    }

    private int uiState = -1;

    /** 待机文案：定时 > 没网提示 > 守卫/问候；定时中每 5 秒自动刷新倒计时。 */
    private void refreshIdleStatus(boolean guard) {
        boolean hulu = engine != null && engine.huluGuardOn();
        long rem = engine != null ? engine.timerRemainingSec() : -1;
        if (rem >= 0) {
            status.setText(hulu ? "葫芦守卫·" + fmtRem(rem) + "后叫你"
                    : guard ? "守卫中·" + fmtRem(rem) + "后叫你"
                    : fmtRem(rem) + "后叫你");
            tickH.removeCallbacks(timerTick);
            tickH.postDelayed(timerTick, 5000);
            return;
        }
        if (engine != null && engine.networkDown()) {
            status.setText(hulu ? "没网·葫芦守卫照常守"
                    : guard ? "没网了·守卫歇会" : "没网了·连上就好");
            return;
        }
        if (!greeted) {
            greeted = true;
            status.setText(timeGreeting());
            eyes.setMood("happy");   // 开屏先给个笑脸
        } else if (hulu) {
            status.setText("葫芦守卫中·连点5下退出");
        } else if (guard) {
            status.setText("呼噜守卫中·点我说话");
        } else {
            status.setText("点我说话");
        }
    }

    private static String fmtRem(long sec) {
        if (sec >= 3600) {
            long h = sec / 3600, m = (sec % 3600) / 60;
            return m > 0 ? h + "时" + m + "分" : h + "小时";
        }
        if (sec >= 60) return (sec / 60) + "分" + (sec % 60 > 0 ? (sec % 60) + "秒" : "");
        return sec + "秒";
    }

    private final android.os.Handler tickH = new android.os.Handler();
    private final Runnable timerTick = new Runnable() {
        @Override public void run() {
            if (engine == null) return;
            if (uiState == XzEngine.ST_IDLE) refreshIdleStatus(engine.snoreGuardOn());
        }
    };

    private boolean greeted = false;

    /** 按时段的开屏问候（拟人：不同时间不同招呼）。 */
    private String timeGreeting() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        int h = c.get(java.util.Calendar.HOUR_OF_DAY);
        if (h >= 5 && h < 9)  return "早上好呀，新的一天";
        if (h >= 9 && h < 12) return "上午好";
        if (h >= 12 && h < 14) return "中午好，吃饭了吗";
        if (h >= 14 && h < 18) return "下午好";
        if (h >= 18 && h < 23) return "晚上好";
        return "这么晚还没睡呀";
    }

    @Override public void onEmotion(String emotion) {
        eyes.setMood(emotion);
    }

    @Override public void onUserText(String text) {
        userLine.setText(text);   // 整行深蓝灰即"你说的"
        updateCard();
    }

    @Override public void onAiText(String text) {
        aiLine.setText(text);     // 整行近黑即"小智说的"
        updateCard();
    }

    /** 卡片显隐：有字幕才显示白卡；空行收起，不占地方（待机时底部干净只剩眼睛）。 */
    private void updateCard() {
        boolean hasUser = userLine.getText().length() > 0;
        boolean hasAi = aiLine.getText().length() > 0;
        userLine.setVisibility(hasUser ? View.VISIBLE : View.GONE);
        aiLine.setVisibility(hasAi ? View.VISIBLE : View.GONE);
        bottom.setVisibility(hasUser || hasAi ? View.VISIBLE : View.GONE);
    }

    @Override public void onActivation(String code, String message) {
        activateBox.setVisibility(View.VISIBLE);
        activateBox.setText("激活码  " + (code != null ? code : "——")
                + "\n手机打开 xiaozhi.me 控制台\n添加设备并输入验证码");
        if (message != null && message.length() > 0)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    @Override public void onError(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
