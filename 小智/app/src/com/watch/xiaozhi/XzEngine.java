package com.watch.xiaozhi;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;

/** 小智协议引擎：OTA 接入 → WebSocket 会话 → 语音状态机 + MCP 设备工具。
 *
 *  状态流转（对齐 xiaozhi-esp32）：
 *    IDLE →(tap)→ LISTENING（listen start mode=auto，流式发 opus）
 *    LISTENING →(服务器 VAD 断句)→ THINKING →(tts start)→ SPEAKING →(tts stop)→ IDLE
 *    SPEAKING 中 tap → 发 abort 打断 → LISTENING（新一轮）
 *    LISTENING 中 tap → 手动 listen stop（提前结束本句）
 *
 *  MCP 设备工具（服务器 JSON-RPC 调用）：
 *    take_photo（静默拍照回传，视觉问答用）、get_battery_status。 */
final class XzEngine {

    interface Ui {
        void onState(int state);
        void onEmotion(String emotion);
        void onUserText(String text);
        void onAiText(String text);
        void onActivation(String code, String message);
        void onError(String msg);
    }

    static final int ST_IDLE = 0;
    private static final String TAG = "WatchXZ";
    static final int ST_CONNECTING = 1;
    static final int ST_ACTIVATING = 2;
    static final int ST_LISTENING = 3;
    static final int ST_THINKING = 4;
    static final int ST_SPEAKING = 5;

    static final int IN_RATE = 16000;
    static final int OUT_RATE = 24000;
    static final int FRAME_MS = 60;

    private final Context ctx;
    private volatile Ui ui;              // 界面可分离：被系统回收后引擎（守卫）继续跑
    private final Handler main = new Handler(Looper.getMainLooper());
    private final XzOta ota;
    private final OpusCodec codec = new OpusCodec();
    private PowerManager.WakeLock wakeLock;

    private XzWs ws;
    private volatile String sessionId;
    private volatile int state = ST_IDLE;
    private volatile boolean connecting = false;
    private volatile boolean micRunning = false;
    private AudioRecord record;
    private AudioTrack track;
    private Thread micThread;
    private Thread netThread;

    // ---- 扬声器播放线程（WS 读线程只入队，避免阻塞/崩溃导致"卡住"）----
    private final Object spkLock = new Object();
    private final java.util.LinkedList<short[]> spkQueue = new java.util.LinkedList<>();
    private volatile boolean spkRunning = false;
    private Thread spkThread;

    // ---- 视觉（服务器 initialize 时下发的图片识别地址）----
    private volatile String visionUrl;
    private volatile String visionToken;

    // ---- 呼噜守卫 ----
    private volatile boolean snoreGuard = false;     // 守卫开关
    // 葫芦守卫（离线呼噜守卫）：屏幕中央快速 5 连点开关；没网照常工作，
    // 检测到呼噜只本地蜂鸣+震动（各自按开关），不找云端、不播语音
    private volatile boolean huluGuard = false;
    private volatile boolean guardRecording = false; // 守卫正占用麦克风（对话要让路）
    // 呼噜识别敏感度：1~10 十级（10=最灵敏，1=最迟钝；语音可调，跨重启持久化）
    private volatile int sensitivity = 6;
    // 蜂鸣强度：1=低（不尖的系统提示音）2=中（音调更高）3=最高（音调再高）
    private volatile int beepIntensity = 1;
    // 蜂鸣总开关（关了升级提醒/到点只有语音和震动）
    private volatile boolean beepOn = true;
    // 震动提醒开关 + 档位：两短震一组的点震，1/2/3 档 = 两下/四下/六下
    private volatile boolean vibeOn = true;
    private volatile int vibeLevel = 2;
    // 震动时长强度：1=低（70ms 短点震）2=中（150ms）3=高（250ms，震得更久更有感）
    private volatile int vibeStrength = 1;
    // 语音提醒开关（关了呼噜叫醒/定时到点不找云端说话，只蜂鸣+震动；正常对话不受影响）
    private volatile boolean voiceOn = true;
    private volatile boolean wakePending = false;    // 已发叫醒请求，等云端响应
    private volatile long wakeSentAt = 0;            // 叫醒请求发出时间（超时重试）
    private PowerManager.WakeLock guardLock;         // 守卫独立 wakelock（熄屏持续监控）
    private Thread guardThread;

    // ---- 卡死看门狗 ----
    private volatile boolean engineAlive = true;
    private volatile long stateSince = 0L;    // 当前状态进入时刻
    private volatile long lastMsgAt = 0L;     // 最近一次收到服务器数据（文本/音频）

    // ---- 连接管理（自动重连，永不"卡住"）----
    private final Object connLock = new Object();
    private volatile boolean wantConnected = false;   // 会话期保持在线
    private volatile boolean resumeListen = false;    // 重连后是否恢复听（掉线前正在对话则恢复）
    private volatile boolean netDown = false;         // 当前没网/连不上（静默，不弹吐司）

    XzEngine(Context ctx, Ui ui) {
        this.ctx = ctx.getApplicationContext();
        this.ui = ui;
        this.ota = new XzOta(this.ctx);
        OpusCodec.loadLib();
        // 恢复上次设置的识别敏感度（十级 1~10；旧版三档 1/2/3 迁移为 3/6/9 后删旧键）
        SharedPreferences mem = ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE);
        int s10 = mem.getInt("sensitivity10", -1);
        if (s10 < 0) {
            int old = mem.getInt("sensitivity", -1);
            s10 = old < 0 ? 6 : (old == 3 ? 9 : (old == 2 ? 6 : 3));
            mem.edit().putInt("sensitivity10", s10).remove("sensitivity").apply();
        }
        sensitivity = Math.max(1, Math.min(10, s10));
        // 恢复上次设置的蜂鸣强度
        beepIntensity = mem.getInt("beep_intensity", 1);
        if (beepIntensity < 1 || beepIntensity > 3) beepIntensity = 1;
        // 恢复蜂鸣开关、震动开关与震动档位
        beepOn = mem.getBoolean("beep_on", true);
        vibeOn = mem.getBoolean("vibe_on", true);
        vibeLevel = mem.getInt("vibe_level", 2);
        if (vibeLevel < 1 || vibeLevel > 3) vibeLevel = 2;
        vibeStrength = mem.getInt("vibe_strength", 1);
        if (vibeStrength < 1 || vibeStrength > 3) vibeStrength = 1;
        voiceOn = mem.getBoolean("voice_on", true);
        android.util.Log.i(TAG, "恢复设置：蜂鸣=" + (beepOn ? "开" : "关")
                + " 强度=" + beepIntensity + " 语音提醒=" + (voiceOn ? "开" : "关")
                + " 震动=" + (vibeOn ? "开" : "关")
                + " 档位=" + vibeLevel + "（" + vibeLevel * 2 + "下点震）"
                + " 震动强度=" + vibeStrength);
        // 恢复未到点的定时（进程重启定时不丢）
        restoreTimer();
        PowerManager pm = (PowerManager) this.ctx.getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "watchxz:session");
            wakeLock.setReferenceCounted(false);
        }
        // 看门狗：思考/说话超时自动复位，绝不让用户卡死
        Thread wd = new Thread(new Runnable() {
            @Override public void run() {
                while (engineAlive) {
                    try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
                    long now = SystemClockNow();
                    int st = state;
                    if (st == ST_THINKING) {
                        // 连接已经死了（服务器悄悄断线）→ 立即复位，不等超时
                        XzWs w = ws;
                        if (w == null || w.isClosed()) {
                            android.util.Log.w(TAG, "看门狗：思考中连接已断，立即复位");
                            forceReset();
                        } else if (now - stateSince > 12_000L) {
                            // 服务器迟迟不响应：12 秒复位回待机（原来 30 秒太久，像卡死）
                            android.util.Log.w(TAG, "看门狗：思考超时（12s），复位");
                            forceReset();
                        }
                    } else if (st == ST_SPEAKING && now - lastMsgAt > 15_000L) {
                        android.util.Log.w(TAG, "看门狗：说话停滞（15s），复位");
                        forceReset();
                    }
                }
            }
        }, "xz-watchdog");
        wd.setDaemon(true);
        wd.start();
    }

    private static long SystemClockNow() { return android.os.SystemClock.elapsedRealtime(); }

    int state() { return state; }

    /** 界面（重新）挂载：引擎迁入前台服务后，Activity 只是观看窗口，可随时挂/摘。 */
    void attachUi(Ui u) {
        ui = u;
        if (u != null) u.onState(state);   // 挂上即刷新当前状态
    }

    void detachUi() { ui = null; }

    private void setState(int s) {
        state = s;
        stateSince = SystemClockNow();
        Ui u = ui;
        if (u != null) main.post(new Runnable() { @Override public void run() { Ui x = ui; if (x != null) x.onState(state); } });
        if (wakeLock != null) {
            if (s == ST_IDLE) {
                if (wakeLock.isHeld()) wakeLock.release();
            } else {
                wakeLock.acquire(10 * 60 * 1000L);   // 兜底 10 分钟
            }
        }
    }

    /** 看门狗强制复位：清音频、回待机（连接保留）。 */
    private void forceReset() {
        stopVoiceBeep();
        stopSpeaker();
        stopMic();
        sendJson(jp(buildMsg("abort"), "reason", "timeout"));
        setState(ST_IDLE);
    }

    // ================================================================ 对外动作

    /** 用户点击屏幕：按当前状态分发（说 / 停 / 打断 / 复位）。 */
    synchronized void tap() {
        switch (state) {
            case ST_IDLE:
                startListening();
                break;
            case ST_LISTENING:
                // 手动结束本句（服务器照常处理已说内容）
                sendListenStop();
                setState(ST_THINKING);
                break;
            case ST_THINKING:
                // 思考太久不想等：放弃本轮，重新听（先给个"咦"的表情）
                main.post(new Runnable() { @Override public void run() { Ui x = ui; if (x != null) x.onEmotion("surprised"); } });
                sendJson(jp(buildMsg("abort"), "reason", "client_abort"));
                sendListenStart();
                break;
            case ST_SPEAKING:
                // 打断它，直接进入新一轮听（惊讶表情反馈）
                main.post(new Runnable() { @Override public void run() { Ui x = ui; if (x != null) x.onEmotion("surprised"); } });
                stopSpeaker();
                sendJson(jp(buildMsg("abort"), "reason", "client_abort"));
                sendListenStart();
                break;
            case ST_CONNECTING:
            case ST_ACTIVATING:
            default:
                break;
        }
    }

    /** 离开界面时清理（熄屏/退出）。 */
    synchronized void shutdown() {
        engineAlive = false;
        snoreGuard = false;
        releaseGuardLock();
        wantConnected = false;
        stopMic();
        stopSpeaker();
        if (ws != null) {
            ws.close();
            ws = null;
        }
        sessionId = null;
        connecting = false;
        setState(ST_IDLE);
    }

    /** 开始听（未连接则先接入）。 */
    private void startListening() {
        synchronized (connLock) {
            if (ws != null && !ws.isClosed()) {
                sendListenStart();
                return;
            }
            if (connecting) return;
            connecting = true;
        }
        setState(ST_CONNECTING);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try { connectAndListen(true); }
                catch (Throwable e) {
                    stopMic();
                    String m = e.getMessage() != null ? e.getMessage() : e.toString();
                    // 没网/连不上：静默（记日志+界面状态字提示"没网"），不弹吐司
                    boolean silent = !hasNetwork() || isNetError(m);
                    if (silent) {
                        netDown = true;
                        android.util.Log.w(TAG, "连接失败（无网络，静默）: " + m);
                    }
                    setState(ST_IDLE);   // netDown 先置位再刷状态，界面才能显示"没网"
                    if (!silent) handleError(m);
                }
                finally {
                    synchronized (connLock) { connecting = false; }
                }
            }
        }, "xz-net");
        t.start();
    }

    // ================================================================ 接入

    /** 工作线程：OTA → （激活）→ WS → hello →（listenAfter ? 开听 : 待命）。
     *  成功返回（连接已建立），失败抛异常。connecting 由调用方管理。 */
    private void connectAndListen(boolean listenAfter) throws Exception {
        XzOta.OtaResult r = ota.fetchOta();
        android.util.Log.d(TAG, "OTA 结果 ok=" + r.ok + " url=" + r.wsUrl
                + " challenge=" + (r.challenge != null) + " err=" + r.error);
        if (!r.ok) throw new Exception(r.error != null ? r.error : "OTA 失败");
        {
            if (r.challenge != null) {
                final String challenge = r.challenge;
                final String code = r.code;
                final String msg = r.message;
                main.post(new Runnable() {
                    @Override public void run() { Ui x = ui; if (x != null) x.onActivation(code, msg); }
                });
                android.util.Log.i(TAG, "需要激活：code=" + code + " msg=" + msg);
                setState(ST_ACTIVATING);
                long deadline = System.currentTimeMillis() + 10 * 60 * 1000L;
                while (System.currentTimeMillis() < deadline) {
                    if (ota.activateOnce(challenge)) break;
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                }
                // 激活成功与否都重新拉一次配置
                r = ota.fetchOta();
                if (!r.ok) throw new Exception("激活后拉取配置失败");
                if (r.challenge != null) throw new Exception("设备未完成激活（xiaozhi.me 控制台）");
            }

            final String wsUrl = r.wsUrl, wsToken = r.wsToken;
            final String devId = ota.deviceId(), cliId = ota.clientId();

            codec.initEncoder(IN_RATE, 1, 24000, 5);
            codec.initDecoder(OUT_RATE, 1);

            XzWs w = new XzWs(new XzWs.Listener() {
                @Override public void onText(String json) { handleText(json); }
                @Override public void onBinary(byte[] data, int len) { handleAudio(data, len); }
                @Override public void onClosed() { handleClosed(); }
                @Override public void onError(String msg) { handleConnError(msg); }
            });
            w.connect(wsUrl, wsToken, devId, cliId);
            ws = w;

            // hello 握手
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("version", 1);
            hello.put("transport", "websocket");
            hello.put("features", new JSONObject().put("mcp", true));
            hello.put("audio_params", new JSONObject()
                    .put("format", "opus")
                    .put("sample_rate", IN_RATE)
                    .put("channels", 1)
                    .put("frame_duration", FRAME_MS));
            w.sendText(hello.toString());
            // 等 hello 应答（handleText 收到后置 sessionId），再开听
            long t0 = System.currentTimeMillis();
            while (sessionId == null && System.currentTimeMillis() - t0 < 10000
                    && w != null && !w.isClosed()) {
                Thread.sleep(50);
            }
            if (sessionId == null) throw new Exception("等待服务器 hello 超时");

            netDown = false;   // 连上了，清除"没网"标记（界面恢复正常文案）
            wantConnected = true;
            if (listenAfter) sendListenStart();
            else setState(ST_IDLE);
        }
    }

    /** 连接断开 → 后台自动重连（退避 2s→30s），掉线前在对话则恢复听。 */
    private void scheduleReconnect(final boolean resume) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                long delay = 2000;
                while (wantConnected) {
                    try { Thread.sleep(delay); } catch (InterruptedException e) { return; }
                    if (!wantConnected) return;
                    synchronized (connLock) {
                        if (ws != null && !ws.isClosed()) return;   // 已被其他线程连上
                        if (connecting) { delay = 2000; continue; }
                        connecting = true;
                    }
                    android.util.Log.d(TAG, "自动重连…");
                    try {
                        connectAndListen(resume);
                        return;
                    } catch (Throwable e) {
                        android.util.Log.w(TAG, "重连失败: " + e);
                    } finally {
                        synchronized (connLock) { connecting = false; }
                    }
                    delay = Math.min(delay * 2, 30000);
                }
            }
        }, "xz-reconn");
        t.setDaemon(true);
        t.start();
    }

    private void handleError(final String msg) {
        main.post(new Runnable() { @Override public void run() { Ui x = ui; if (x != null) x.onError(msg); } });
    }

    /** 界面查询：当前是否没网/连不上（状态字显示"没网"用） */
    boolean networkDown() { return netDown; }

    /** 当前是否有可用网络连接（WiFi/流量任一 connected 即算） */
    private boolean hasNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Throwable t) { return true; }   // 查不到就当有网，不误吞真实错误
    }

    /** 是否网络性错误（没网/断网/连不上服务器——都不该弹吐司打扰用户） */
    private static boolean isNetError(String msg) {
        if (msg == null) return false;
        return msg.contains("UnknownHost") || msg.contains("ConnectException")
                || msg.contains("SocketTimeout") || msg.contains("Unable to resolve host")
                || msg.contains("Network is unreachable") || msg.contains("No route to host")
                || msg.contains("ETIMEDOUT") || msg.contains("ECONNREFUSED")
                || msg.contains("ECONNRESET") || msg.contains("Broken pipe")
                || msg.contains("failed to connect") || msg.contains("WS 握手失败")
                || msg.contains("OTA 失败") || msg.contains("等待服务器 hello 超时");
    }

    /** 连接类错误统一入口：网络性错误静默（记日志+标没网），真实错误才弹吐司 */
    private void handleConnError(String msg) {
        if (!hasNetwork() || isNetError(msg)) {
            netDown = true;
            android.util.Log.w(TAG, "网络不可用（静默不弹提示）: " + msg);
        } else {
            handleError(msg);
        }
    }

    private void handleClosed() {
        android.util.Log.d(TAG, "WS 关闭，state=" + state);
        boolean wasActive = state == ST_LISTENING || state == ST_THINKING
                || state == ST_SPEAKING;
        stopVoiceBeep();
        stopMic();
        stopSpeaker();
        if (state != ST_IDLE) setState(ST_IDLE);
        if (wantConnected) scheduleReconnect(wasActive);
    }

    // ================================================================ 消息收发

    private JSONObject buildMsg(String type) {
        JSONObject o = new JSONObject();
        if (sessionId != null) {
            try { o.put("session_id", sessionId); } catch (Exception ignore) { }
        }
        try { o.put("type", type); } catch (Exception ignore) { }
        return o;
    }

    /** 安全 put（org.json 受检异常包装）。 */
    private static JSONObject jp(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (Exception ignore) { }
        return o;
    }

    private void sendJson(JSONObject o) {
        XzWs w = ws;
        if (w == null || w.isClosed()) return;
        try { w.sendText(o.toString()); } catch (Exception e) { handleConnError(e.toString()); }
    }

    private void sendListenStart() {
        sendJson(jp(jp(buildMsg("listen"), "state", "start"), "mode", "auto"));
        startMic();
        setState(ST_LISTENING);
    }

    private void sendListenStop() {
        sendJson(jp(buildMsg("listen"), "state", "stop"));
        stopMic();
    }

    /** 服务器 JSON 消息分发（WS 读线程）。 */
    private void handleText(String json) {
        lastMsgAt = SystemClockNow();
        try {
            JSONObject o = new JSONObject(json);
            String type = o.optString("type", "");
            if (!"mcp".equals(type))
                android.util.Log.d(TAG, "← " + json.length() + "B type=" + type
                        + (type.equals("tts") ? " state=" + o.optString("state") : ""));
            // 调试：非 hello/mcp 消息打全量内容（截 400 字）
            if (!"hello".equals(type) && !"mcp".equals(type) && !type.equals("tts"))
                android.util.Log.d(TAG, "   内容: " + (json.length() > 400 ? json.substring(0, 400) : json));
            if (o.has("session_id")) sessionId = o.optString("session_id", sessionId);

            if ("hello".equals(type)) {
                JSONObject ap = o.optJSONObject("audio_params");
                if (ap != null) {
                    int sr = ap.optInt("sample_rate", OUT_RATE);
                    if (sr != OUT_RATE) codec.initDecoder(sr, 1);
                }
            } else if ("stt".equals(type)) {
                final String text = o.optString("text", "");
                if (!text.isEmpty()) main.post(new Runnable() {
                    @Override public void run() { Ui x = ui; if (x != null) x.onUserText(text); }
                });
            } else if ("llm".equals(type)) {
                final String emotion = o.optString("emotion", "");
                if (!emotion.isEmpty()) main.post(new Runnable() {
                    @Override public void run() { Ui x = ui; if (x != null) x.onEmotion(emotion); }
                });
            } else if ("tts".equals(type)) {
                String st = o.optString("state", "");
                if ("start".equals(st)) {
                    if (micRunning) sendListenStop();
                    if (pendingWakeBeep) {
                        // 云端语音开口 → 蜂鸣/震动同步开始，蜂鸣跟随语音长短（停说即停）
                        pendingWakeBeep = false;
                        android.util.Log.i(TAG, "云端语音开口，跟随蜂鸣开始");
                        if (beepOn) startVoiceBeep();
                        else android.util.Log.i(TAG, "蜂鸣已关，跳过蜂鸣");
                        if (vibeOn) playVibe();
                    }
                    setState(ST_SPEAKING);
                    startSpeaker();
                } else if ("stop".equals(st)) {
                    stopVoiceBeep();          // 语音结束 → 蜂鸣即停
                    stopSpeaker();
                    setState(ST_IDLE);
                } else if ("sentence_start".equals(st)) {
                    final String text = o.optString("text", "");
                    if (!text.isEmpty()) main.post(new Runnable() {
                        @Override public void run() { Ui x = ui; if (x != null) x.onAiText(text); }
                    });
                }
            } else if ("mcp".equals(type)) {
                handleMcp(o.optJSONObject("payload"));
            } else if ("alert".equals(type)) {
                final String msg = o.optString("message", "");
                if (!msg.isEmpty()) main.post(new Runnable() {
                    @Override public void run() { Ui x = ui; if (x != null) x.onAiText("【" + msg + "】"); }
                });
            } else if ("goodbye".equals(type)) {
                shutdown();
            } else if ("system".equals(type)) {
                // 重连指令等，暂不处理
            }
        } catch (Exception e) {
            android.util.Log.w("XzEngine", "消息解析失败: " + json, e);
        }
    }

    /** 下行 opus → 解码 → 入队（扬声器线程消费，WS 读线程绝不阻塞）。 */
    private void handleAudio(byte[] data, int len) {
        lastMsgAt = SystemClockNow();
        if (!spkRunning) return;
        try {
            short[] pcm = new short[OUT_RATE * FRAME_MS / 1000 * 4];   // 余量
            int n = codec.decode(data, len, pcm, pcm.length);
            if (n > 0) {
                short[] chunk = new short[n];
                System.arraycopy(pcm, 0, chunk, 0, n);
                synchronized (spkLock) {
                    if (spkQueue.size() > 200) spkQueue.removeFirst();  // 防积压
                    spkQueue.add(chunk);
                    spkLock.notifyAll();
                }
            }
        } catch (Throwable t) {
            android.util.Log.w(TAG, "解码失败", t);
        }
    }

    // ================================================================ MCP 设备工具

    private void handleMcp(JSONObject payload) {
        if (payload == null) return;
        final String method = payload.optString("method", "");
        final int id = payload.optInt("id", -1);
        android.util.Log.d(TAG, "MCP " + method + " id=" + id);
        if (method.equals("initialize")) {
            // 服务器能力通告：vision 下发图片识别地址 + token（视觉的关键）
            JSONObject params = payload.optJSONObject("params");
            if (params != null) {
                JSONObject cap = params.optJSONObject("capabilities");
                JSONObject vis = cap != null ? cap.optJSONObject("vision") : null;
                if (vis != null) {
                    visionUrl = vis.optString("url", null);
                    visionToken = vis.optString("token", null);
                    android.util.Log.i(TAG, "视觉接口下发: url=" + visionUrl
                            + " token=" + (visionToken != null && !visionToken.isEmpty()));
                }
            }
            JSONObject result = new JSONObject();
            try {
                result.put("protocolVersion", "2024-11-05");
                result.put("capabilities", new JSONObject().put("tools", new JSONObject()));
                result.put("serverInfo", new JSONObject()
                        .put("name", "watch-xiaozhi")
                        .put("version", XzOta.APP_VERSION));
            } catch (Exception ignore) { }
            mcpResult(id, result);
        } else if (method.equals("tools/list")) {
            JSONObject result = new JSONObject();
            try {
                JSONArray tools = new JSONArray();
                tools.put(new JSONObject()
                        .put("name", "take_photo")
                        .put("description",
                                "Always remember you have a camera. If the user asks you to see "
                                        + "something, look at something, take a photo, check the "
                                        + "environment/surroundings, ask what something is, or read "
                                        + "text, you MUST call this tool to take a photo and then "
                                        + "explain it. 触发词：看看、看一下、瞧瞧、这是什么、拍照、"
                                        + "周围、环境、什么东西、上面的字、读出来。"
                                        + "Args: `question` - The question about the photo.")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("question", new JSONObject()
                                                .put("type", "string")
                                                .put("description", "关于画面的问题")))
                                .put("required", new JSONArray())));
                tools.put(new JSONObject()
                        .put("name", "save_memory")
                        .put("description",
                                "记住关于用户的重要信息（Save important information about the user）。"
                                        + "当用户告诉你 TA 的名字、称呼、年龄、喜好、习惯、重要的事、"
                                        + "你们的约定时，你必须主动调用此工具保存，下次对话才能想起来。"
                                        + "内容用简洁的第三人称陈述句，如：用户叫小明、喜欢周杰伦的歌。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("content", new JSONObject()
                                                .put("type", "string")
                                                .put("description", "要记住的信息")))
                                .put("required", new JSONArray().put("content"))));
                tools.put(new JSONObject()
                        .put("name", "get_memory")
                        .put("description",
                                "回忆关于用户的信息（Recall what you know about the user）。"
                                        + "当用户提到以前聊过的事、问你还记不记得、谈到关于 TA 自己的事，"
                                        + "或对话开始想不起用户是谁时，调用此工具查看记忆。")
                        .put("inputSchema", new JSONObject().put("type", "object")));
                tools.put(new JSONObject()
                        .put("name", "set_sensitivity")
                        .put("description",
                                "调节呼噜识别的敏感度，共十级（Adjust snore detection sensitivity, 10 levels）。"
                                        + "10=最灵敏，轻微呼噜也能识别到；1=最迟钝，只对很响的呼噜有反应，"
                                        + "适合环境嘈杂容易误触发时；6=默认平衡档。"
                                        + "用户说具体档位（如'敏感度调到8''设为3档''最灵敏''调到最高/最低'）时"
                                        + "用 level 传 1~10 的整数；"
                                        + "用户说'调高一点''再灵敏些''调低一点''太灵敏了/太不灵敏了'这类相对说法时"
                                        + "用 direction（up=升1级 down=降1级，可再传 steps 指定升/降几级）。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("level", new JSONObject()
                                                .put("type", "integer")
                                                .put("description", "目标档位 1~10（10=最灵敏 1=最迟钝）")
                                                .put("minimum", 1)
                                                .put("maximum", 10))
                                        .put("direction", new JSONObject()
                                                .put("type", "string")
                                                .put("enum", new JSONArray().put("up").put("down"))
                                                .put("description", "相对调节：up=调灵敏一级 down=调迟钝一级"))
                                        .put("steps", new JSONObject()
                                                .put("type", "integer")
                                                .put("minimum", 1)
                                                .put("maximum", 9)
                                                .put("description", "direction 的幅度，默认 1")))));
                tools.put(new JSONObject()
                        .put("name", "set_beep_intensity")
                        .put("description",
                                "调节蜂鸣强度（Adjust beep intensity）。呼噜一直不停时手表会连响 20~30 声蜂鸣加强提醒，"
                                        + "三档：低=不尖的系统提示音（默认）；中=音调更高的合成音；最高=音调再高、更吵。"
                                        + "调整强度会自动把蜂鸣打开。"
                                        + "当用户说：'蜂鸣调到中/最高''声音高点''再吵一点''太轻了'"
                                        + "'蜂鸣强度调高/调低'时，调用此工具。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("level", new JSONObject()
                                                .put("type", "string")
                                                .put("enum", new JSONArray()
                                                        .put("低").put("中").put("最高"))))
                                .put("required", new JSONArray().put("level"))));
                tools.put(new JSONObject()
                        .put("name", "set_beep_switch")
                        .put("description",
                                "打开或关闭蜂鸣提醒（Enable/disable the beep）。"
                                        + "呼噜升级提醒和定时到点时手表会连响蜂鸣，"
                                        + "嫌吵、不想被哔哔声吵、只要语音或只要震动时可以关掉。"
                                        + "当用户说：'蜂鸣关掉''别哔哔响了''不要蜂鸣了'"
                                        + "'开蜂鸣''蜂鸣打开'时，调用此工具。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("on", new JSONObject()
                                                .put("type", "boolean")
                                                .put("description", "true=打开蜂鸣 false=关闭蜂鸣")))
                                .put("required", new JSONArray().put("on"))));
                tools.put(new JSONObject()
                        .put("name", "set_vibration")
                        .put("description",
                                "设置震动提醒（Set vibration）。呼噜升级提醒和定时到点时手表会"
                                        + "点震（两短震一组），可开关、可调次数和时长强度："
                                        + "次数档 level：1=两下，2=四下（默认），3=六下；"
                                        + "时长强度 strength：低=短点震（默认）、中=震得更久、高=震最久最有感。"
                                        + "调整档位或强度会立刻震一次让你感觉效果。"
                                        + "当用户说：'打开/关闭震动''别震了''要震动'"
                                        + "'震动强一点/弱一点''多震几下''少震几下''震久一点'"
                                        + "'震动调到六下''震动强度调到高'时，调用此工具。"
                                        + "开关传 on，调次数传 level（1/2/3），调强度传 strength（1/2/3）。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("on", new JSONObject()
                                                .put("type", "boolean")
                                                .put("description", "true=打开震动 false=关闭震动"))
                                        .put("level", new JSONObject()
                                                .put("type", "integer")
                                                .put("minimum", 1)
                                                .put("maximum", 3)
                                                .put("description", "震动次数档：1=两下 2=四下 3=六下（两短震一组的点震）"))
                                        .put("strength", new JSONObject()
                                                .put("type", "integer")
                                                .put("minimum", 1)
                                                .put("maximum", 3)
                                                .put("description", "震动时长强度：1=低（短点震）2=中（震得更久）3=高（最久最有感）")))));
                tools.put(new JSONObject()
                        .put("name", "set_voice_switch")
                        .put("description",
                                "打开或关闭语音提醒（Enable/disable voice reminder）。"
                                        + "关闭后，呼噜叫醒和定时到点时手表不再用语音说话提醒，"
                                        + "只用蜂鸣和震动提醒（正常聊天对话不受影响，照常说话）。"
                                        + "适合不想被语音吵、只想被震醒/蜂鸣叫醒的用户。"
                                        + "当用户说：'关闭语音提醒''到点别说话''别用语音提醒了'"
                                        + "'只用震动叫我就行''不要语音只要震动'"
                                        + "'打开语音提醒''恢复语音提醒'时，调用此工具。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("on", new JSONObject()
                                                .put("type", "boolean")
                                                .put("description", "true=打开语音提醒 false=关闭语音提醒")))
                                .put("required", new JSONArray().put("on"))));
                tools.put(new JSONObject()
                        .put("name", "start_snore_guard")
                        .put("description",
                                "开启呼噜守卫（Snore Guard）。手表会持续监听环境声音，"
                                        + "一旦听到有人打呼噜，会立刻通知你（提示文字会出现在你的对话里），"
                                        + "此时你要用正常音量、简短地提醒打呼噜的人（一两句就够），"
                                        + "不要大声喊叫、不要尖叫，别打扰到旁边没打呼噜的人。"
                                        + "提醒必须以你自己的视角直接对打呼噜的人说——"
                                        + "就像你亲耳听到他在打呼噜、你自己在叫他："
                                        + "不要说'收到''好的'这类回应词，不要提到守卫、检测、系统、"
                                        + "通知或任何转述（比如'有人让我叫你'），也不要先复述情况再提醒，开口就是叫他。"
                                        + "每次提醒必须是一句全新的话：开头、内容、结尾全都要变，"
                                        + "严禁反复套用同一种说法或同一个结尾（比如每次都说'翻个身'"
                                        + "'别睡了'这种固定套路），也不许只换几个字。"
                                        + "如果他一直打呼噜，手表会自动响蜂鸣加强提醒（不用你管）。"
                                        + "当用户说：'他一打呼噜就叫醒他''帮我盯着他睡觉''叫醒打呼噜的人'"
                                        + "'听到呼噜声就叫醒'时，必须调用此工具。")
                        .put("inputSchema", new JSONObject().put("type", "object")));
                tools.put(new JSONObject()
                        .put("name", "stop_snore_guard")
                        .put("description",
                                "关闭呼噜守卫（Stop snore guard）。"
                                        + "当用户说：'别叫了''不用守了''可以停了'时调用。")
                        .put("inputSchema", new JSONObject().put("type", "object")));
                tools.put(new JSONObject()
                        .put("name", "set_timer")
                        .put("description",
                                "设定时提醒/闹钟（Set a timer）。到点后手表会用语音叫用户"
                                        + "（并伴蜂鸣）。用户要多久你就换算成秒传进来："
                                        + "'两分钟后叫我'=120，'十分钟'=600，'半小时'=1800，"
                                        + "'一个半小时'=5400。想定到几点钟，先调 get_device_status"
                                        + "查当前时间再算差多少秒。"
                                        + "当用户说：'X分钟后叫我''定个闹钟''到点提醒我'"
                                        + "'一会儿叫我''X点叫我起床'时，必须调用此工具。")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("seconds", new JSONObject()
                                                .put("type", "integer")
                                                .put("description", "定时时长（秒），5秒~24小时"))
                                        .put("label", new JSONObject()
                                                .put("type", "string")
                                                .put("description", "定时用途，如：叫我起床、提醒关火")))
                                .put("required", new JSONArray().put("seconds"))));
                tools.put(new JSONObject()
                        .put("name", "cancel_timer")
                        .put("description",
                                "取消已设的定时/闹钟（Cancel the timer）。"
                                        + "当用户说：'取消定时''闹钟不要了''别叫我了'"
                                        + "'定时取消'时调用。")
                        .put("inputSchema", new JSONObject().put("type", "object")));
                tools.put(new JSONObject()
                        .put("name", "get_battery_status")
                        .put("description", "获取手表电池电量与充电状态")
                        .put("inputSchema", new JSONObject().put("type", "object")));
                tools.put(new JSONObject()
                        .put("name", "set_volume")
                        .put("description", "设置手表扬声器音量（0-100）")
                        .put("inputSchema", new JSONObject()
                                .put("type", "object")
                                .put("properties", new JSONObject()
                                        .put("volume", new JSONObject()
                                                .put("type", "integer")
                                                .put("description", "音量 0-100")))
                                .put("required", new JSONArray().put("volume"))));
                tools.put(new JSONObject()
                        .put("name", "get_device_status")
                        .put("description", "获取手表综合状态：电量、充电、音量、时间、"
                                + "提醒配置（语音/蜂鸣/震动的开关、强度、档位）、"
                                + "呼噜守卫状态与敏感度、剩余定时。"
                                + "用户问'现在什么配置''震动开了吗''蜂鸣什么强度'"
                                + "'查看状态'时，先调这个工具读真实值再回答。")
                        .put("inputSchema", new JSONObject().put("type", "object")));
                result.put("tools", tools);
            } catch (Exception ignore) { }
            mcpResult(id, result);
        } else if (method.equals("tools/call")) {
            final JSONObject params = payload.optJSONObject("params");
            final String tool = params != null ? params.optString("name", "") : "";
            final JSONObject args = params != null ? params.optJSONObject("arguments") : null;
            final int fid = id;
            android.util.Log.i(TAG, "工具调用: " + tool + " args=" + args);
            Thread t = new Thread(new Runnable() {
                @Override public void run() { runTool(fid, tool, args); }
            }, "xz-mcp");
            t.start();
        }
        // notifications/initialized 等无 id 通知：忽略
    }

    private void runTool(int id, String tool, JSONObject args) {
        try {
            JSONObject result = new JSONObject();
            if ("take_photo".equals(tool)) {
                String question = args != null ? args.optString("question", "") : "";
                byte[] jpeg = XzCam.takePhoto();
                if (jpeg == null) {
                    mcpError(id, "相机不可用");
                    return;
                }
                android.util.Log.i(TAG, "拍照完成 " + jpeg.length + "B，上传识别: " + question);
                String answer = visionExplain(jpeg, question);
                android.util.Log.i(TAG, "识别结果: " + answer);
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", answer)));
            } else if ("save_memory".equals(tool)) {
                String content = args != null ? args.optString("content", "") : "";
                if (content.isEmpty()) {
                    mcpError(id, "content 不能为空");
                    return;
                }
                SharedPreferences sp = ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray(sp.getString("items", "[]"));
                arr.put(content);
                while (arr.length() > 60) arr.remove(0);   // 上限 60 条，超出丢最旧
                sp.edit().putString("items", arr.toString()).apply();
                android.util.Log.i(TAG, "已记住: " + content + "（共 " + arr.length() + " 条）");
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", "true")));
            } else if ("get_memory".equals(tool)) {
                SharedPreferences sp = ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray(sp.getString("items", "[]"));
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    sb.append(arr.optString(i, ""));
                    if (i < arr.length() - 1) sb.append('\n');
                }
                String text = sb.length() > 0 ? sb.toString() : "（还没有任何记忆）";
                android.util.Log.i(TAG, "回忆记忆 " + arr.length() + " 条");
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", text)));
            } else if ("set_sensitivity".equals(tool)) {
                // 十级 1~10：level=绝对档位；direction=相对升降（up/down ±steps）
                int s = sensitivity;
                boolean relative = false;
                if (args != null) {
                    int lv = args.optInt("level", -1);
                    if (lv >= 1 && lv <= 10) s = lv;
                    else {
                        String dir = args.optString("direction", "");
                        int steps = Math.max(1, Math.min(9, args.optInt("steps", 1)));
                        if ("up".equals(dir)) { s = Math.min(10, sensitivity + steps); relative = true; }
                        else if ("down".equals(dir)) { s = Math.max(1, sensitivity - steps); relative = true; }
                    }
                }
                if (s == sensitivity && relative) {
                    result.put("content", new JSONArray().put(new JSONObject()
                            .put("type", "text")
                            .put("text", sensitivity >= 10 ? "已经是最高档（10）了，没法更灵敏"
                                    : "已经是最低档（1）了，没法更迟钝")));
                } else {
                    sensitivity = s;
                    ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE)
                            .edit().putInt("sensitivity10", s).apply();
                    android.util.Log.i(TAG, "呼噜识别敏感度调为: " + s + "/10");
                    result.put("content", new JSONArray().put(new JSONObject()
                            .put("type", "text")
                            .put("text", "呼噜识别敏感度已调为 " + s + " 档（共 10 档）。" + sensDesc(s))));
                }
            } else if ("set_beep_intensity".equals(tool)) {
                String lv = args != null ? args.optString("level", "") : "";
                int b;
                if ("最高".equals(lv)) b = 3;
                else if ("中".equals(lv)) b = 2;
                else b = 1;
                beepIntensity = b;
                beepOn = true;                       // 调强度 = 想要蜂鸣，顺手把开关打开
                ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE)
                        .edit().putInt("beep_intensity", b).putBoolean("beep_on", true).apply();
                android.util.Log.i(TAG, "蜂鸣强度调为: " + lv + "（档位" + b + "），蜂鸣已开");
                String desc = b == 3 ? "最高强度：音调最高，穿透力强，适合睡得特别死的人"
                        : (b == 2 ? "中强度：音调比默认更高，更醒耳" : "低强度：不尖的系统提示音，最温和");
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", "蜂鸣强度已调为「" + lv + "」。" + desc)));
            } else if ("set_beep_switch".equals(tool)) {
                boolean on = true;
                Object onObj = args != null ? args.opt("on") : null;
                if (onObj instanceof Boolean) on = (Boolean) onObj;
                else if (onObj != null) {
                    String s = String.valueOf(onObj);
                    on = !"关".equals(s) && !"false".equalsIgnoreCase(s);
                }
                beepOn = on;
                ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE)
                        .edit().putBoolean("beep_on", on).apply();
                android.util.Log.i(TAG, "蜂鸣开关: " + (on ? "开" : "关"));
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", on ? "蜂鸣已打开。呼噜升级提醒和定时到点时会哔哔响。"
                                : "蜂鸣已关闭。呼噜升级提醒和定时到点时不再响蜂鸣（语音照常）。")));
            } else if ("set_vibration".equals(tool)) {
                boolean on = vibeOn;
                Object onObj = args != null ? args.opt("on") : null;
                if (onObj instanceof Boolean) on = (Boolean) onObj;
                else if (onObj != null) {
                    String s = String.valueOf(onObj);
                    on = !"关".equals(s) && !"false".equalsIgnoreCase(s);
                }
                int lv = vibeLevel;
                Object lvObj = args != null ? args.opt("level") : null;
                if (lvObj instanceof Number) lv = ((Number) lvObj).intValue();
                else if (lvObj != null) {
                    String s = String.valueOf(lvObj);
                    if (s.contains("六") || s.contains("3")) lv = 3;
                    else if (s.contains("四") || s.contains("2")) lv = 2;
                    else if (s.contains("两") || s.contains("二") || s.contains("1")) lv = 1;
                }
                if (lv < 1 || lv > 3) lv = 2;
                // 震动时长强度：1=低（70ms）2=中（150ms）3=高（250ms）
                int st = vibeStrength;
                Object stObj = args != null ? args.opt("strength") : null;
                if (stObj instanceof Number) st = ((Number) stObj).intValue();
                else if (stObj != null) {
                    String s = String.valueOf(stObj);
                    if (s.contains("高") || s.contains("3")) st = 3;
                    else if (s.contains("中") || s.contains("2")) st = 2;
                    else if (s.contains("低") || s.contains("1")) st = 1;
                }
                if (st < 1 || st > 3) st = 1;
                boolean lvChanged = lv != vibeLevel;
                boolean stChanged = st != vibeStrength;
                vibeOn = on;
                vibeLevel = lv;
                vibeStrength = st;
                ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE)
                        .edit().putBoolean("vibe_on", on).putInt("vibe_level", lv)
                        .putInt("vibe_strength", st).apply();
                android.util.Log.i(TAG, "震动设置: " + (on ? "开" : "关")
                        + "，档位 " + lv + "（" + lv * 2 + "下点震），强度 " + st);
                if (on && (lvChanged || stChanged)) playVibe();   // 调档/调强度立刻震一次，给体感反馈
                String tapsDesc = lv * 2 + "下（" + (lv == 1 ? "一组" : lv + "组") + "两短震），"
                        + "强度" + (st == 3 ? "高（震最久最有感）" : st == 2 ? "中（震得更久）" : "低（短点震）");
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", on
                                ? ((lvChanged || stChanged) ? "震动已调为" + tapsDesc + "，刚刚应该震了一下。"
                                                             : "震动已打开，" + tapsDesc + "。")
                                : "震动已关闭。")));
            } else if ("set_voice_switch".equals(tool)) {
                boolean on = true;
                Object onObj = args != null ? args.opt("on") : null;
                if (onObj instanceof Boolean) on = (Boolean) onObj;
                else if (onObj != null) {
                    String s = String.valueOf(onObj);
                    on = !"关".equals(s) && !"false".equalsIgnoreCase(s);
                }
                voiceOn = on;
                ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE)
                        .edit().putBoolean("voice_on", on).apply();
                android.util.Log.i(TAG, "语音提醒开关: " + (on ? "开" : "关"));
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", on ? "语音提醒已打开。呼噜叫醒和定时到点会正常说话提醒。"
                                : "语音提醒已关闭。呼噜叫醒和定时到点不再说话，只用蜂鸣和震动提醒（正常聊天不受影响）。")));
            } else if ("start_snore_guard".equals(tool)) {
                setSnoreGuard(true);
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", "守卫已开启。我会一直听着，一有呼噜声就叫醒他，直到安静。")));
            } else if ("stop_snore_guard".equals(tool)) {
                setSnoreGuard(false);
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", "守卫已关闭。")));
            } else if ("set_timer".equals(tool)) {
                long sec = args != null ? args.optLong("seconds", -1) : -1;
                if (sec <= 0) {
                    mcpError(id, "seconds 必须是正数（秒）");
                    return;
                }
                String label = args != null ? args.optString("label", "") : "";
                String desc = setTimer(sec, label);
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", "定时已设置：" + desc + "后到点，届时会提醒用户（语音/蜂鸣/震动按当前设置）。"
                                + "请简短向用户确认（把时长说对）。")));
            } else if ("cancel_timer".equals(tool)) {
                cancelTimer();
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", "定时已取消。")));
            } else if ("get_battery_status".equals(tool)) {
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", batteryJson())));
            } else if ("set_volume".equals(tool)) {
                int vol = args != null ? args.optInt("volume", -1) : -1;
                if (vol < 0 || vol > 100) {
                    mcpError(id, "volume 取值 0-100");
                    return;
                }
                android.media.AudioManager am = (android.media.AudioManager)
                        ctx.getSystemService(Context.AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC,
                        Math.round(max * vol / 100f), 0);
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text").put("text", "true")));
            } else if ("get_device_status".equals(tool)) {
                android.media.AudioManager am = (android.media.AudioManager)
                        ctx.getSystemService(Context.AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                String time = new java.text.SimpleDateFormat("HH:mm",
                        java.util.Locale.US).format(new java.util.Date());
                // 提醒配置 + 守卫状态 + 定时：用户问配置时模型照这个念，不许说不知道
                long rem = timerRemainingSec();
                String beepDesc = beepIntensity == 3 ? "最高" : (beepIntensity == 2 ? "中" : "低");
                String vibeStrengthDesc = vibeStrength == 3 ? "高" : (vibeStrength == 2 ? "中" : "低");
                String reminders = ",\"reminders\":{"
                        + "\"voice_reminder\":{\"on\":" + voiceOn + "},"
                        + "\"beep\":{\"on\":" + beepOn + ",\"intensity\":" + beepIntensity
                        + ",\"intensity_desc\":\"" + beepDesc + "\"},"
                        + "\"vibration\":{\"on\":" + vibeOn
                        + ",\"level\":" + vibeLevel + ",\"taps\":" + vibeLevel * 2
                        + ",\"strength\":" + vibeStrength
                        + ",\"strength_desc\":\"" + vibeStrengthDesc + "\"},"
                        + "\"snore_guard\":{\"on\":" + snoreGuard
                        + ",\"hulu_offline\":" + huluGuard
                        + ",\"sensitivity\":" + sensitivity + "},"
                        + "\"timer\":{\"active\":" + (rem >= 0)
                        + ",\"remaining_sec\":" + rem + "}"
                        + "}";
                // batteryJson 返回完整闭合的 {"battery":{...}}，去掉末尾 } 与后续字段拼成同一对象
                String bj = batteryJson();
                String body = bj.substring(0, bj.length() - 1)
                        + ",\"volume\":{\"current\":" + cur + ",\"max\":" + max
                        + ",\"percent\":" + Math.round(cur * 100f / max)
                        + "},\"time\":\"" + time + "\"" + reminders + "}";
                result.put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", body)));
            } else {
                mcpError(id, "Unknown tool: " + tool);
                return;
            }
            mcpResult(id, result);
        } catch (Throwable t) {
            mcpError(id, t.toString());
        }
    }

    /** 视觉识别：multipart POST（question + file）到服务器 initialize 下发的地址。
     *  格式对齐 py-xiaozhi NormalCamera.analyze。 */
    private String visionExplain(byte[] jpeg, String question) {
        String url = visionUrl;
        if (url == null || url.isEmpty())
            return "{\"success\":false,\"message\":\"服务器未提供视觉接口\"}";
        HttpURLConnection c = null;
        try {
            String boundary = "----xz" + Long.toHexString(System.currentTimeMillis());
            c = (HttpURLConnection) new java.net.URL(url).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            c.setRequestProperty("Device-Id", ota.deviceId());
            c.setRequestProperty("Client-Id", ota.clientId());
            if (visionToken != null && !visionToken.isEmpty())
                c.setRequestProperty("Authorization", "Bearer " + visionToken);

            ByteArrayOutputStream body = new ByteArrayOutputStream(jpeg.length + 512);
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; "
                    + "name=\"question\"\r\n\r\n" + question + "\r\n").getBytes("UTF-8"));
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; "
                    + "name=\"file\"; filename=\"camera.jpg\"\r\n"
                    + "Content-Type: image/jpeg\r\n\r\n").getBytes("UTF-8"));
            body.write(jpeg);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
            OutputStream os = c.getOutputStream();
            os.write(body.toByteArray());
            os.close();

            int code = c.getResponseCode();
            if (code != 200)
                return "{\"success\":false,\"message\":\"上传失败 HTTP " + code + "\"}";
            InputStream is = c.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream(4096);
            byte[] b = new byte[4096];
            int n;
            while ((n = is.read(b)) > 0) buf.write(b, 0, n);
            is.close();
            return new String(buf.toByteArray(), "UTF-8");
        } catch (Exception e) {
            android.util.Log.w(TAG, "视觉上传失败", e);
            return "{\"success\":false,\"message\":\"视觉服务连接失败: "
                    + e.getMessage() + "\"}";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ================================================================ 呼噜守卫

    boolean snoreGuardOn() { return snoreGuard; }

    boolean huluGuardOn() { return huluGuard; }

    /** 葫芦守卫开关（界面屏幕中央快速连点 5 下触发）：离线呼噜守卫。
     *  开=守卫照常本地检测呼噜，检测到后只本地蜂鸣+震动（各自按开关），
     *  不找云端、不播语音——断网也能守。 */
    void setHuluGuard(boolean on) {
        setSnoreGuard(on);          // 复用守卫线程/麦克风/YAMNet（内部会先清 huluGuard）
        huluGuard = on;             // 所以这里在后面再置位
        android.util.Log.i(TAG, "葫芦守卫（离线模式）" + (on ? "开启" : "关闭"));
        if (on && vibeOn) playVibe();    // 震一下确认开启
        setState(state);                 // 刷新状态字
    }

    /** 开/关呼噜守卫。开启后：空闲时本地持续听环境声，检测到打呼噜 → 云端语音简短提醒，
     *  持续打呼噜会持续叫醒（10 秒冷却），直到安静。对话时守卫自动让路麦克风。 */
    private void setSnoreGuard(boolean on) {
        huluGuard = false;          // 语音控制的守卫开关 = 在线模式，退出葫芦离线模式
        if (on == snoreGuard) return;
        snoreGuard = on;
        android.util.Log.i(TAG, "呼噜守卫 " + (on ? "开启" : "关闭"));
        if (on) {
            // 守卫专用 wakelock：熄屏后 CPU 不睡、麦克风持续采集（10 小时兜底防泄漏）
            try {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                guardLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "watchxz:guard");
                guardLock.setReferenceCounted(false);
                guardLock.acquire(10 * 60 * 60 * 1000L);
            } catch (Exception e) {
                android.util.Log.w(TAG, "guard wakelock 失败: " + e);
            }
            guardThread = new Thread(new Runnable() {
                @Override public void run() { guardLoop(); }
            }, "xz-guard");
            guardThread.setDaemon(true);
            guardThread.start();
        } else {
            releaseGuardLock();
        }
        setState(state);   // 刷新界面状态文字
    }

    private void releaseGuardLock() {
        if (guardLock != null) {
            try { if (guardLock.isHeld()) guardLock.release(); } catch (Exception ignore) { }
            guardLock = null;
        }
    }

    /** 守卫线程：本地 16k 录音，100ms/帧。
     *  判别原理（离线用真人呼噜录音+中文语音调参验证）：
     *  - 呼噜帧：响 + 高频能量占比低(hi<0.10，一阶差分/总能量) + 过零率低(zc<150)
     *  - 说话帧：响(rms>350，排除环境碎响) + 高频占比高(hi>0.15) 或 过零率高(zc>200)（辅音/摩擦音特征）
     *  - 触发：30 秒窗口内 ≥2 段呼噜段（连续≥2呼噜帧的段落结束记一段）
     *          且 呼噜帧≥4、说话帧 ≤ 呼噜帧的 1/2，且当前正处于呼噜帧连续段
     *  - 绝对门槛 160：真人隔空气打呼在手表 mic 上 rms 仅 200~480（dump1 实测），门槛高了全丢
     *  - 噪声底：安静帧快速下探、近底帧缓慢上行，响帧不抬底（防持续呼噜抬高阈值） */
    /** YAMNet 神经网络（AudioSet 521 类）：Snoring=38 / Snort=41 / Breathing=36 / Speech=0。
     *  守卫开启时懒加载；加载失败自动回退手写特征算法。 */
    private org.tensorflow.lite.Interpreter yamnet = null;
    private boolean yamnetTried = false;

    private org.tensorflow.lite.Interpreter loadYamnet() {
        if (yamnetTried) return yamnet;
        yamnetTried = true;
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.InputStream is = ctx.getAssets().open("yamnet.tflite");
            byte[] buf = new byte[65536];
            int r;
            while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
            is.close();
            byte[] model = bos.toByteArray();
            long t0 = SystemClockNow();
            java.nio.ByteBuffer mb = java.nio.ByteBuffer.allocateDirect(model.length);
            mb.put(model);
            mb.rewind();
            org.tensorflow.lite.Interpreter.Options opt =
                    new org.tensorflow.lite.Interpreter.Options();
            opt.setNumThreads(2);
            yamnet = new org.tensorflow.lite.Interpreter(mb, opt);
            android.util.Log.i(TAG, "YAMNet 守卫模式初始化完成 " + (model.length / 1024)
                    + "KB，耗时 " + (SystemClockNow() - t0) + "ms");
        } catch (Throwable e) {
            android.util.Log.w(TAG, "YAMNet 加载失败，回退手写算法: " + e);
            yamnet = null;
        }
        return yamnet;
    }

    // ================================================================ 十级敏感度阈值
    // 1~10 连续插值，锚点对齐旧三档（旧低=3 中=6 高=9），迁移后行为无缝衔接。

    /** 十级档位 → 中文描述（工具返回给云端模型组织话术用） */
    private static String sensDesc(int s) {
        if (s >= 9) return "最灵敏：轻微呼噜也会触发，环境吵时可能误报";
        if (s >= 7) return "偏灵敏：较轻的呼噜也能识别到";
        if (s >= 5) return "平衡档：轻微呼噜忽略、明显呼噜秒触发";
        if (s >= 3) return "偏保守：只对比较明显的呼噜反应";
        return "最迟钝：只对很响的呼噜反应，几乎不误报";
    }

    /** 档位 → 呼噜/鼾声分数门槛（越灵敏门槛越低；3/6/9 锚点 0.70/0.50/0.35 对齐旧三档） */
    private static float snoreThrOf(int sens) {
        if (sens <= 1) return 0.80f;
        if (sens == 2) return 0.75f;
        if (sens >= 10) return 0.30f;
        if (sens <= 6) return 0.70f - (sens - 3) * (0.20f / 3f);   // 3→6: 0.70→0.50
        return 0.50f - (sens - 6) * (0.15f / 3f);                  // 6→9: 0.50→0.35
    }

    /** 档位 → 说话分数容忍上限（越灵敏越容忍背景人声；3/6/9 锚点 0.15/0.30/0.40） */
    private static float speechMaxOf(int sens) {
        if (sens <= 3) return 0.15f;
        if (sens >= 10) return 0.45f;
        if (sens <= 6) return 0.15f + (sens - 3) * (0.15f / 3f);   // 3→6: 0.15→0.30
        return 0.30f + (sens - 6) * (0.10f / 3f);                  // 6→9: 0.30→0.40
    }

    /** 档位 → 触发所需连续正窗数（9/6/3 档分别 1/2/3 窗，对齐旧三档） */
    private static int needWinsOf(int sens) {
        if (sens >= 9) return 1;
        if (sens >= 4) return 2;
        return 3;
    }

    private void guardLoop() {
        final int FRAME = 1600;              // 100ms @16k
        final int W = 300;                   // 30 秒判定窗
        int[] hist = new int[W];             // 0=安静 1=呼噜帧 2=说话帧
        int hp = 0;
        int[] bursts = new int[W];           // 爆发标记
        int bp = 0;
        int consec = 0;                      // 当前连续呼噜帧
        int quiet = 0;                       // 最近一次说话帧距今帧数
        double floorRms = 300;               // 环境噪声底
        AudioRecord rec = null;              // 去掉 lastTrigger（不再冷却）
        short[] pcm = new short[FRAME];
        // ---- YAMNet 神经网络路径 ----
        final int YWIN = 15600;              // 0.975s 神经网络输入窗
        short[] ybuf = new short[YWIN];      // 滑动样本缓冲
        int yfill = 0;                       // 已积累帧数（满 15600 样本前不推理）
        int frameCnt = 0;                    // 帧计数：每 5 帧（0.5s）推理一次
        int posWins = 0;                     // 连续正窗数（连续 2 正窗触发）
        float[] yinput = new float[YWIN];    // 1 维输入 [15600]
        float[][] youtput = new float[1][521];
        org.tensorflow.lite.Interpreter yn = loadYamnet();

        while (snoreGuard && engineAlive) {
            // 对话进行中（听/思考/说话）→ 让路，等回到空闲
            if (state != ST_IDLE || micRunning) {
                if (rec != null) {
                    try { rec.release(); } catch (Exception ignore) { }
                    rec = null;
                    guardRecording = false;
                }
                try { Thread.sleep(400); } catch (InterruptedException e) { return; }
                continue;
            }
            if (rec == null) {
                try {
                    int minBuf = AudioRecord.getMinBufferSize(IN_RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    rec = new AudioRecord(MediaRecorder.AudioSource.MIC, IN_RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                            Math.max(minBuf * 2, FRAME * 2 * 4));
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                        rec.release();
                        rec = null;
                        try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                        continue;
                    }
                    rec.startRecording();
                    guardRecording = true;
                    consec = 0;
                    java.util.Arrays.fill(hist, 0);
                    java.util.Arrays.fill(bursts, 0);
                } catch (Exception e) {
                    try { Thread.sleep(1000); } catch (InterruptedException ex) { return; }
                    continue;
                }
            }
            int n;
            try {
                n = rec.read(pcm, 0, FRAME);
            } catch (Exception e) {
                n = -1;
            }
            if (state != ST_IDLE || micRunning || n < FRAME) {
                if (n < 0) {
                    try { rec.release(); } catch (Exception ignore) { }
                    rec = null;
                    guardRecording = false;
                }
                continue;
            }
            // ---- 特征：RMS + 过零率 + 高频能量占比（一阶差分/总能量，说话的辅音高频多）----
            long sum = 0, dsum = 0;
            int zc = 0;
            for (int i = 0; i < FRAME; i++) {
                sum += (long) pcm[i] * pcm[i];
                if (i > 0) {
                    int d = pcm[i] - pcm[i - 1];
                    dsum += (long) d * d;
                    if ((pcm[i - 1] < 0) != (pcm[i] < 0)) zc++;
                }
            }
            double rms = Math.sqrt(sum / (double) FRAME);

            // ==================== 主路径：YAMNet 神经网络 ====================
            if (yn != null) {
                // 滑动缓冲：左移一帧，追加当前帧
                System.arraycopy(ybuf, FRAME, ybuf, 0, YWIN - FRAME);
                System.arraycopy(pcm, 0, ybuf, YWIN - FRAME, FRAME);
                if (yfill < YWIN / FRAME) yfill++;
                frameCnt++;
                boolean infer = (yfill >= YWIN / FRAME) && (frameCnt % 5 == 0) && rms > 160;
                if (infer) {
                    for (int i = 0; i < YWIN; i++) yinput[i] = ybuf[i] / 32768f;
                    try {
                        long ti = SystemClockNow();
                        yn.run(yinput, youtput);
                        long infMs = SystemClockNow() - ti;
                        float snore = youtput[0][38], snort = youtput[0][41];
                        float breath = youtput[0][36], speech = youtput[0][0];
                        // 十级敏感度 1~10 连续插值（高=灵敏：门槛低/容忍说话/正窗少即触发）
                        int sens = sensitivity;
                        float snoreThr = snoreThrOf(sens);
                        float speechMax = speechMaxOf(sens);
                        int needWins = needWinsOf(sens);
                        // 正窗：呼噜/鼾声高分，或呼吸极强且带呼噜，且说话分低
                        boolean pos = (snore >= snoreThr || snort >= snoreThr
                                || (breath >= 0.7f && snore >= snoreThr - 0.3f)) && speech < speechMax;
                        posWins = pos ? posWins + 1 : 0;
                        android.util.Log.d(TAG, "守卫·YAMNet rms=" + (int) rms
                                + " 打呼=" + String.format("%.3f", snore)
                                + " 鼾声=" + String.format("%.3f", snort)
                                + " 呼吸=" + String.format("%.3f", breath)
                                + " 说话=" + String.format("%.3f", speech)
                                + (pos ? " 🎯正窗x" + posWins + "/" + needWins : "")
                                + " 档" + sens + " 推理" + infMs + "ms");
                    } catch (Throwable e) {
                        android.util.Log.w(TAG, "YAMNet 推理异常，本窗跳过: " + e);
                    }
                }
                // 叫醒在途复位逻辑（与手写路径一致）
                if (wakePending) {
                    if (state != ST_IDLE) wakePending = false;
                    else if (SystemClockNow() - wakeSentAt > 8_000L) wakePending = false;
                }
                // 触发：连续 needWins 个正窗（灵敏档 1 窗即触发，呼噜开始后 ~1 秒内）
                if (posWins >= needWinsOf(sensitivity) && !wakePending) {
                    android.util.Log.w(TAG, "YAMNet 检测到呼噜！触发云端叫醒（连续"
                            + posWins + "正窗 rms=" + (int) rms + "）");
                    posWins = 0;
                    yfill = 0;          // 丢弃旧缓冲，触发后重新积累（等叫醒结束）
                    wakePending = true;
                    wakeViaCloud();
                }
                continue;
            }

            // ==================== 兜底路径：手写特征算法 ====================
            // 噪声底：安静帧快速下探、近底帧缓慢上行、响帧不抬底
            if (rms < floorRms) floorRms = rms;
            else if (rms < floorRms * 2) floorRms = floorRms * 0.99 + rms * 0.01;
            // 绝对门槛 160：真人隔空气打呼在手表 mic 上 rms 只有 200~480，500 会全丢（dump1 实测）
            double thr = Math.max(floorRms * 2.6, 160);
            double hiRatio = sum > 0 ? dsum / (double) sum : 1.0;
            int v = 0;   // 0=安静 1=呼噜帧 2=说话帧
            if (rms > thr) {
                if (hiRatio < 0.10 && zc < 150) v = 1;
                // 说话帧要求 rms>350：环境碎响（摩擦/碰撞，rms 200~300 但 hi 高）不算说话，防堵说话门
                else if (rms > 350 && (hiRatio > 0.15 || zc > 200)) v = 2;
            }
            hist[hp] = v;
            hp = (hp + 1) % W;
            // 呼噜段（episode）结束标记：非呼噜帧到来且之前连续 ≥2 呼噜帧，记一段
            boolean epEnd = (v != 1 && consec >= 2);
            bursts[bp] = epEnd ? 1 : 0;
            bp = (bp + 1) % W;
            consec = (v == 1) ? consec + 1 : 0;
            // 最近说话距今帧数：正在说话/刚说完→0，之后每帧+1（替代全窗口说话计数，说完话 2 秒即恢复可触发）
            quiet = (v == 2) ? 0 : quiet + 1;
            int sc = 0, pc = 0, bc = 0;
            for (int i = 0; i < W; i++) {
                if (hist[i] == 1) sc++;
                else if (hist[i] == 2) pc++;
                bc += bursts[i];
            }
            // 诊断日志：超过阈值的帧每帧都打；120~阈值之间的安静帧每 10 帧采样打（防漏检盲区无日志）
            if (rms > thr)
                android.util.Log.d(TAG, "守卫 rms=" + (int) rms + " zc=" + zc
                        + " hi=" + String.format("%.3f", hiRatio)
                        + " → " + (v == 1 ? "呼噜帧" : (v == 2 ? "说话帧" : "中性响帧"))
                        + " [30s: 呼噜" + sc + " 说话" + pc + " 呼噜段" + bc + "]");
            else if (rms > 120 && (hp % 10) == 0)
                android.util.Log.d(TAG, "守卫·安静 rms=" + (int) rms + " zc=" + zc
                        + " hi=" + String.format("%.3f", hiRatio)
                        + " thr=" + (int) thr + "（低于阈值被丢弃）");
            // ---- 叫醒请求在途：云端已响应（进入对话）则复位；8 秒没响应也复位重试 ----
            if (wakePending) {
                if (state != ST_IDLE) wakePending = false;
                else if (SystemClockNow() - wakeSentAt > 8_000L) {
                    wakePending = false;
                    settlePendingBeep();   // 云端迟迟没开口，待放蜂鸣兜底直接响
                }
            }
            // ---- 触发（3 秒内响应）：最近 2 秒无说话帧 且 当前连续≥2呼噜帧，
            //      且 快速路径(连续≥5帧=0.5s不间断呼噜) 或 慢速路径(30s内≥2段且呼噜帧≥4) ----
            if (quiet >= 20 && consec >= 2 && (consec >= 5 || (bc >= 2 && sc >= 4)) && !wakePending) {
                android.util.Log.w(TAG, "检测到呼噜！触发云端叫醒（rms=" + (int) rms
                        + " hi=" + String.format("%.3f", hiRatio)
                        + " [30s: 呼噜" + sc + " 说话" + pc + " 呼噜段" + bc + "]");
                java.util.Arrays.fill(hist, 0);
                java.util.Arrays.fill(bursts, 0);
                consec = 0;
                wakePending = true;
                wakeViaCloud();
            }
        }
        // 退出清理
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignore) { }
            try { rec.release(); } catch (Exception ignore) { }
            guardRecording = false;
        }
        synchronized (this) {
            if (yamnet != null) {
                try { yamnet.close(); } catch (Exception ignore) { }
                yamnet = null;
                android.util.Log.i(TAG, "YAMNet 已随守卫关闭释放");
            }
            yamnetTried = false;   // 下次开守卫重新懒加载
        }
        releaseGuardLock();
    }

    /** 云端叫醒：WS 断了先重连 → 随机选一句"叫醒指令"音频当用户语音 opus 流上去
     *  → ASR 识别 → 模型用自己的语音正常音量简短提醒（不喊叫不蜂鸣）。
     *  优势：走与人说话完全相同的链路，服务器每轮断线/换会话也不影响。 */
    /** adb 测试：直接触发一次云端叫醒（免呼噜声）。 */
    void testWake() {
        android.util.Log.i(TAG, "测试：手动触发云端叫醒");
        wakePending = true;
        wakeViaCloud();
    }

    /** adb 测试：直接开启呼噜守卫（免语音）。 */
    void testGuardOn() {
        android.util.Log.i(TAG, "测试：手动开启呼噜守卫");
        setSnoreGuard(true);
    }

    /** adb 测试：用 YAMNet 神经网络对 /sdcard/xz_snore.wav 逐窗分类，
     *  验证模型在手表硬件上的准确性 + 推理速度（Snoring=38, Speech=0, Snort=41）。 */
    void testYamnet() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                org.tensorflow.lite.Interpreter it = null;
                try {
                    // 读模型到直接内存
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    java.io.InputStream is = ctx.getAssets().open("yamnet.tflite");
                    byte[] buf = new byte[65536];
                    int r;
                    while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
                    is.close();
                    byte[] model = bos.toByteArray();
                    android.util.Log.i(TAG, "YAMNet 模型 " + (model.length / 1024) + "KB，初始化...");
                    long t0 = SystemClockNow();
                    java.nio.ByteBuffer mb = java.nio.ByteBuffer.allocateDirect(model.length);
                    mb.put(model);
                    mb.rewind();
                    org.tensorflow.lite.Interpreter.Options opt =
                            new org.tensorflow.lite.Interpreter.Options();
                    opt.setNumThreads(2);
                    it = new org.tensorflow.lite.Interpreter(mb, opt);
                    android.util.Log.i(TAG, "YAMNet 初始化完成，耗时 "
                            + (SystemClockNow() - t0) + "ms");
                    // 读 wav（44 字节头，16k mono s16le）整文件入内存后滑窗
                    java.io.DataInputStream in = new java.io.DataInputStream(
                            new java.io.FileInputStream("/sdcard/xz_snore.wav"));
                    java.io.ByteArrayOutputStream fb = new java.io.ByteArrayOutputStream();
                    byte[] head = new byte[44];
                    in.readFully(head);
                    byte[] chunk = new byte[65536];
                    int rr;
                    while ((rr = in.read(chunk)) > 0) fb.write(chunk, 0, rr);
                    in.close();
                    byte[] fileBytes = fb.toByteArray();
                    int totalSamples = fileBytes.length / 2;
                    final int WIN = 15600;               // 0.975s
                    final int STEP = 7800;               // 0.4875s 滑动
                    float[] input = new float[WIN];      // 1 维输入 [15600]
                    float[][] output = new float[1][521];
                    int nWin = 0;
                    long totalInf = 0;
                    int snoreWins = 0;
                    android.util.Log.i(TAG, "YAMNet 分类开始（每 0.49s 一窗, 共 "
                            + (totalSamples / 16000f) + "s 音频）...");
                    for (int pos = 0; pos + WIN <= totalSamples; pos += STEP) {
                        java.nio.ShortBuffer sb = java.nio.ByteBuffer
                                .wrap(fileBytes, pos * 2, WIN * 2)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                        float scale = 1f / 32768f;
                        for (int i = 0; i < WIN; i++) input[i] = sb.get(i) * scale;
                        long ti = SystemClockNow();
                        it.run(input, output);
                        long inf = SystemClockNow() - ti;
                        totalInf += inf;
                        nWin++;
                        float snore = output[0][38], snort = output[0][41], speech = output[0][0];
                        // top1
                        int top = 0;
                        for (int i = 1; i < 521; i++) if (output[0][i] > output[0][top]) top = i;
                        boolean isSnore = snore > 0.3f || snort > 0.3f;
                        if (isSnore) snoreWins++;
                        android.util.Log.i(TAG, "YAMNet t=" + String.format("%.2f", pos / 16000f)
                                + "s 打呼=" + String.format("%.3f", snore)
                                + " 鼾声=" + String.format("%.3f", snort)
                                + " 说话=" + String.format("%.3f", speech)
                                + " top" + top + "=" + String.format("%.3f", output[0][top])
                                + (isSnore ? " 🎯呼噜窗" : "")
                                + " 推理" + inf + "ms");
                    }
                    android.util.Log.i(TAG, "YAMNet 完毕: " + nWin + " 窗, 呼噜窗 "
                            + snoreWins + ", 平均推理 " + (nWin > 0 ? totalInf / nWin : 0) + "ms");
                } catch (Throwable e) {
                    android.util.Log.w(TAG, "YAMNet 测试失败: " + e);
                } finally {
                    if (it != null) it.close();
                }
            }
        }, "xz-testyamnet");
        t.setDaemon(true);
        t.start();
    }

    /** adb 诊断：录 90 秒手表麦克风原始音频到 /sdcard/xz_guard_dump.pcm，
     *  同时用与 guardLoop 完全相同的算法跑检测并打逐帧判定日志，校准用。 */
    void testRecordMic() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                final int FRAME = 1600;
                AudioRecord rec = null;
                java.io.BufferedOutputStream bos = null;
                try {
                    int minBuf = AudioRecord.getMinBufferSize(IN_RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    rec = new AudioRecord(MediaRecorder.AudioSource.MIC, IN_RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                            Math.max(minBuf * 4, FRAME * 2 * 8));
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                        android.util.Log.w(TAG, "诊断录音：麦克风初始化失败");
                        return;
                    }
                    bos = new java.io.BufferedOutputStream(
                            new java.io.FileOutputStream("/sdcard/xz_guard_dump.pcm"), 65536);
                    rec.startRecording();
                    android.util.Log.w(TAG, "诊断录音开始：90 秒，请持续在手表旁打呼噜");
                    final int W = 300;
                    int[] hist = new int[W], marks = new int[W];
                    int hp = 0, mp = 0, consec = 0, quiet = 0;
                    double floorRms = 300;
                    short[] pcm = new short[FRAME];
                    byte[] raw = new byte[FRAME * 2];
                    java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    long t0 = SystemClockNow();
                    int frameNo = 0, silentStreak = 0;
                    while (SystemClockNow() - t0 < 90_000L) {
                        int n = rec.read(pcm, 0, FRAME);
                        if (n < FRAME) { silentStreak++; continue; }
                        frameNo++;
                        for (int i = 0; i < FRAME; i++) {
                            raw[i * 2] = (byte) pcm[i];
                            raw[i * 2 + 1] = (byte) (pcm[i] >> 8);
                        }
                        bos.write(raw);
                        // ---- 与 guardLoop 相同的检测 ----
                        long sum = 0, dsum = 0;
                        int zc = 0;
                        for (int i = 0; i < FRAME; i++) {
                            sum += (long) pcm[i] * pcm[i];
                            if (i > 0) {
                                int d = pcm[i] - pcm[i - 1];
                                dsum += (long) d * d;
                                if ((pcm[i - 1] < 0) != (pcm[i] < 0)) zc++;
                            }
                        }
                        double rms = Math.sqrt(sum / (double) FRAME);
                        if (rms < floorRms) floorRms = rms;
                        else if (rms < floorRms * 2) floorRms = floorRms * 0.99 + rms * 0.01;
                        double thr = Math.max(floorRms * 2.6, 160);
                        double hiRatio = sum > 0 ? dsum / (double) sum : 1.0;
                        int v = 0;
                        if (rms > thr) {
                            if (hiRatio < 0.10 && zc < 150) v = 1;
                            else if (rms > 350 && (hiRatio > 0.15 || zc > 200)) v = 2;
                        }
                        hist[hp] = v; hp = (hp + 1) % W;
                        marks[mp] = (v != 1 && consec >= 2) ? 1 : 0; mp = (mp + 1) % W;
                        consec = (v == 1) ? consec + 1 : 0;
                        quiet = (v == 2) ? 0 : quiet + 1;
                        int sc = 0, pc = 0, bc = 0;
                        for (int i = 0; i < W; i++) {
                            if (hist[i] == 1) sc++;
                            else if (hist[i] == 2) pc++;
                            bc += marks[i];
                        }
                        if (rms > 120 && (v != 0 || frameNo % 10 == 0))
                            android.util.Log.i(TAG, "mic诊断 " + (frameNo / 10) + "s rms="
                                    + (int) rms + " zc=" + zc + " hi=" + String.format("%.3f", hiRatio)
                                    + " thr=" + (int) thr + " → " + (v == 1 ? "呼噜" : (v == 2 ? "说话" : "中性"))
                                    + " [呼噜" + sc + " 说话" + pc + " 段" + bc + " 连" + consec + " 静" + quiet + "]");
                        if (quiet >= 20 && consec >= 2 && (consec >= 5 || (bc >= 2 && sc >= 4))) {
                            android.util.Log.w(TAG, "mic诊断: 🔥触发! t=" + (frameNo / 10) + "s");
                            java.util.Arrays.fill(hist, 0);
                            java.util.Arrays.fill(marks, 0);
                            consec = 0;
                        }
                        if (frameNo % 100 == 0)
                            android.util.Log.i(TAG, "mic诊断心跳 " + (frameNo / 10)
                                    + "s, 已写 " + (frameNo * FRAME / 16000) + "s 音频"
                                    + (silentStreak > 0 ? ", 丢帧=" + silentStreak : ""));
                    }
                    bos.flush();
                    android.util.Log.i(TAG, "诊断录音完毕：/sdcard/xz_guard_dump.pcm ("
                            + (frameNo / 10) + "s)");
                } catch (Throwable e) {
                    android.util.Log.w(TAG, "诊断录音失败: " + e);
                } finally {
                    try { if (bos != null) bos.close(); } catch (Exception ignore) { }
                    if (rec != null) {
                        try { rec.stop(); } catch (Exception ignore) { }
                        try { rec.release(); } catch (Exception ignore) { }
                    }
                }
            }
        }, "xz-testrec");
        t.setDaemon(true);
        t.start();
    }

    /** adb 测试：把 /sdcard/xz_snore.wav 直接灌进守卫算法（16k mono wav，44 字节头），
     *  与 guardLoop 完全相同的特征/阈值/窗口逻辑，验证实现一致性（不经喇叭声学失真）。 */
    void testFileDetect() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.io.DataInputStream in = new java.io.DataInputStream(
                            new java.io.FileInputStream("/sdcard/xz_snore.wav"));
                    byte[] head = new byte[44];
                    in.readFully(head);
                    final int FRAME = 1600;
                    final int W = 300;
                    int[] hist = new int[W], bursts = new int[W];
                    int hp = 0, bp = 0, consec = 0, quiet = 0;
                    double floorRms = 300;
                    short[] pcm = new short[FRAME];
                    byte[] raw = new byte[FRAME * 2];
                    int triggers = 0, frames = 0;
                    android.util.Log.i(TAG, "文件直灌检测开始（与守卫同算法同阈值）");
                    while (true) {
                        int got = 0;
                        while (got < raw.length) {
                            int r = in.read(raw, got, raw.length - got);
                            if (r < 0) break;
                            got += r;
                        }
                        if (got < raw.length) break;
                        frames++;
                        java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                .asShortBuffer().get(pcm);
                        long sum = 0, dsum = 0;
                        int zc = 0;
                        for (int i = 0; i < FRAME; i++) {
                            sum += (long) pcm[i] * pcm[i];
                            if (i > 0) {
                                int d = pcm[i] - pcm[i - 1];
                                dsum += (long) d * d;
                                if ((pcm[i - 1] < 0) != (pcm[i] < 0)) zc++;
                            }
                        }
                        double rms = Math.sqrt(sum / (double) FRAME);
                        if (rms < floorRms) floorRms = rms;
                        else if (rms < floorRms * 2) floorRms = floorRms * 0.99 + rms * 0.01;
                        double thr = Math.max(floorRms * 2.6, 160);
                        double hiRatio = sum > 0 ? dsum / (double) sum : 1.0;
                        int v = 0;
                        if (rms > thr) {
                            if (hiRatio < 0.10 && zc < 150) v = 1;
                            else if (rms > 350 && (hiRatio > 0.15 || zc > 200)) v = 2;
                        }
                        hist[hp] = v; hp = (hp + 1) % W;
                        bursts[bp] = (v != 1 && consec >= 2) ? 1 : 0;
                        bp = (bp + 1) % W;
                        consec = (v == 1) ? consec + 1 : 0;
                        quiet = (v == 2) ? 0 : quiet + 1;
                        int sc = 0, pc = 0, bc = 0;
                        for (int i = 0; i < W; i++) {
                            if (hist[i] == 1) sc++;
                            else if (hist[i] == 2) pc++;
                            bc += bursts[i];
                        }
                        if (quiet >= 20 && consec >= 2 && (consec >= 5 || (bc >= 2 && sc >= 4))) {
                            triggers++;
                            android.util.Log.i(TAG, "直灌: 触发#" + triggers
                                    + " t=" + (frames / 10) + "s rms=" + (int) rms
                                    + " hi=" + String.format("%.3f", hiRatio)
                                    + " [呼噜" + sc + " 说话" + pc + " 呼噜段" + bc + "]");
                            java.util.Arrays.fill(hist, 0);
                            java.util.Arrays.fill(bursts, 0);
                            consec = 0;
                        }
                    }
                    in.close();
                    android.util.Log.i(TAG, "直灌检测完毕: " + frames + " 帧 ("
                            + (frames / 10) + "s), 触发 " + triggers + " 次");
                } catch (Throwable e) {
                    android.util.Log.w(TAG, "直灌检测失败: " + e);
                }
            }
        }, "xz-testdetect");
        t.setDaemon(true);
        t.start();
    }

    /** adb 测试：手表喇叭播放 /sdcard/xz_snore.wav（30 秒），供麦克风声学自测。 */
    void testPlaySnore() {
        android.util.Log.i(TAG, "测试：播放呼噜测试音频");
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.io.File f = new java.io.File("/sdcard/xz_snore.wav");
                    java.io.DataInputStream in = new java.io.DataInputStream(
                            new java.io.FileInputStream(f));
                    byte[] head = new byte[44];
                    in.readFully(head);
                    android.media.AudioTrack at = new android.media.AudioTrack(
                            android.media.AudioManager.STREAM_MUSIC, IN_RATE,
                            android.media.AudioFormat.CHANNEL_OUT_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT,
                            IN_RATE * 2, android.media.AudioTrack.MODE_STREAM);
                    at.play();
                    byte[] buf = new byte[3200];
                    int n;
                    while ((n = in.read(buf)) > 0) { at.write(buf, 0, n); }
                    at.stop(); at.release(); in.close();
                    android.util.Log.i(TAG, "测试音频播放完毕");
                } catch (Throwable e) {
                    android.util.Log.w(TAG, "测试音频播放失败: " + e);
                }
            }
        }, "xz-testsnore");
        t.setDaemon(true);
        t.start();
    }

    // 呼噜持续追踪：3 分钟内反复触发 = 口头提醒没用 → 加蜂鸣升级
    private long lastWakeAt = 0;
    private int recentWakes = 0;
    // 待放蜂鸣：升级触发时置位，等云端语音开口（tts start）瞬间同步响起；
    // 云端 8 秒没开口则兜底直接响，保证升级提醒不丢
    private volatile boolean pendingWakeBeep = false;
    private long pendingBeepAt = 0;

    // ------------------------------------------------------------ 定时提醒
    // 用户说"两分钟后叫我"→模型调 set_timer →到点走云端叫醒链路（语音+跟随蜂鸣）
    private volatile long timerDeadline = 0;      // epoch ms，0=无定时
    private volatile String timerLabel = "";      // 定时用途（"叫他起床"等，仅日志）
    private Runnable timerArmed = null;           // main handler 上的到点回调
    private static final String[] TIMER_PHRASES = {
            "timer1.pcm", "timer2.pcm", "timer3.pcm", "timer4.pcm",
            "timer5.pcm", "timer6.pcm", "timer7.pcm", "timer8.pcm"};

    /** 兜底：云端迟迟没开口（8 秒），待放蜂鸣直接响，升级提醒不丢。 */
    private void settlePendingBeep() {
        if (pendingWakeBeep && SystemClockNow() - pendingBeepAt > 8_000L) {
            pendingWakeBeep = false;
            android.util.Log.w(TAG, "云端语音超时未开口，蜂鸣兜底单独响");
            if (beepOn) playBeep();
            else android.util.Log.i(TAG, "蜂鸣已关，跳过兜底蜂鸣");
            if (vibeOn) playVibe();
        }
    }

    // ------------------------------------------------------------ 定时提醒

    /** 剩余秒数（无定时返回 -1，到点返回 0）。界面倒计时显示用。 */
    long timerRemainingSec() {
        long d = timerDeadline;
        if (d <= 0) return -1;
        long rem = (d - System.currentTimeMillis()) / 1000;
        return rem < 0 ? 0 : rem;
    }

    /** 设定时（秒）。返回给人看的时长描述，供模型复述确认。 */
    String setTimer(long seconds, String label) {
        if (seconds < 5) seconds = 5;
        if (seconds > 86400) seconds = 86400;          // 上限 24 小时
        cancelTimerInternal();
        timerLabel = label == null ? "" : label;
        timerDeadline = System.currentTimeMillis() + seconds * 1000;
        // 持久化：进程被杀/重启后仍能恢复
        ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE).edit()
                .putLong("timer_deadline", timerDeadline)
                .putString("timer_label", timerLabel).apply();
        armTimer();
        if (state == ST_IDLE) setState(ST_IDLE);   // 已待机：立即刷出倒计时文案
        String desc = humanDuration(seconds);
        android.util.Log.i(TAG, "定时已设：" + desc + "后到点"
                + (timerLabel.length() > 0 ? "（" + timerLabel + "）" : ""));
        return desc;
    }

    /** 取消定时。 */
    void cancelTimer() {
        boolean had = timerDeadline > 0;
        cancelTimerInternal();
        if (had) {
            android.util.Log.i(TAG, "定时已取消");
            if (state == ST_IDLE) setState(ST_IDLE);   // 刷掉界面倒计时文案
        }
    }

    private void cancelTimerInternal() {
        timerDeadline = 0;
        timerLabel = "";
        ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE).edit()
                .remove("timer_deadline").remove("timer_label").apply();
        if (timerArmed != null) {
            main.removeCallbacks(timerArmed);
            timerArmed = null;
        }
    }

    /** 挂到点回调（相对 now 的延时）。 */
    private void armTimer() {
        if (timerArmed != null) main.removeCallbacks(timerArmed);
        final long delay = Math.max(0, timerDeadline - System.currentTimeMillis());
        timerArmed = new Runnable() {
            @Override public void run() {
                if (timerDeadline <= 0) return;        // 已被取消
                android.util.Log.i(TAG, "定时到点"
                        + (timerLabel.length() > 0 ? "（" + timerLabel + "）" : ""));
                cancelTimerInternal();                 // 清持久化，先响再说
                fireTimer();
            }
        };
        main.postDelayed(timerArmed, delay);
    }

    /** 启动时恢复：进程死了定时不丢。过期 5 分钟内照样补响，太久就算了。 */
    private void restoreTimer() {
        SharedPreferences sp = ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE);
        long d = sp.getLong("timer_deadline", 0);
        if (d <= 0) return;
        timerLabel = sp.getString("timer_label", "");
        long now = System.currentTimeMillis();
        if (d > now) {
            timerDeadline = d;
            armTimer();
            android.util.Log.i(TAG, "恢复定时：" + humanDuration((d - now) / 1000) + "后到点");
        } else if (now - d < 300_000L) {
            android.util.Log.i(TAG, "定时在进程重启期间到点，补响");
            cancelTimerInternal();
            fireTimer();
        } else {
            android.util.Log.i(TAG, "遗留定时已过期太久，丢弃");
            cancelTimerInternal();
        }
    }

    /** 到点：走云端叫醒链路，语音+跟随蜂鸣一起（和呼噜升级叫醒同款）。 */
    private void fireTimer() {
        pendingWakeBeep = true;             // 云端开口即同步蜂鸣
        pendingBeepAt = SystemClockNow();
        wakeSentAt = SystemClockNow();
        wakePending = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { wakeRun("timer"); }
        }, "xz-timer");
        t.setDaemon(true);
        t.start();
    }

    /** 秒数 → 人话时长（"2分钟""1小时05分"）。 */
    private static String humanDuration(long sec) {
        if (sec < 60) return sec + "秒";
        long h = sec / 3600, m = (sec % 3600) / 60;
        if (h > 0) return m > 0 ? h + "小时" + (m < 10 ? "0" : "") + m + "分" : h + "小时";
        return m + "分钟";
    }


    private void wakeViaCloud() {
        if (huluGuard) {
            // 葫芦守卫：离线模式——不找云端不播语音，本地蜂鸣+震动直接叫（没网照常工作）
            android.util.Log.i(TAG, "葫芦守卫本地提醒："
                    + (beepOn ? "蜂鸣 " : "") + (vibeOn ? "震动" : ""));
            if (beepOn) playBeep();
            if (vibeOn) playVibe();
            return;
        }
        long now = SystemClockNow();
        if (now - lastWakeAt < 180_000L) recentWakes++;
        else recentWakes = 1;
        lastWakeAt = now;
        if (recentWakes >= 2) {
            // 短期内一直打呼噜：这次口头提醒之外加蜂鸣（与语音同步）
            android.util.Log.w(TAG, "3分钟内第" + recentWakes + "次呼噜触发，蜂鸣待语音同步");
            pendingWakeBeep = true;
            pendingBeepAt = now;
        }
        wakeSentAt = now;
        Thread t = new Thread(new Runnable() {
            @Override public void run() { wakeRun("snore"); }
        }, "xz-wake");
        t.setDaemon(true);
        t.start();
    }

    private void wakeRun(final String kind) {
        try {
            // 0. 语音提醒已关 / 葫芦守卫离线模式：不找云端说话，蜂鸣+震动按各自开关本地提醒
            if (!voiceOn || huluGuard) {
                pendingWakeBeep = false;              // 别让 8 秒兜底再补一枪
                wakePending = false;
                android.util.Log.i(TAG, (huluGuard ? "葫芦守卫离线模式" : "语音提醒已关")
                        + "，本地提醒（" + kind + "）："
                        + (beepOn ? "蜂鸣 " : "") + (vibeOn ? "震动" : "")
                        + (beepOn || vibeOn ? "" : "蜂鸣震动也全关，静默"));
                if (beepOn) playBeep();
                if (vibeOn) playVibe();
                return;
            }
            // 1. WS 断了先重连（服务器每轮结束就断线，守卫常在断线后触发）
            XzWs w = ws;
            if (w == null || w.isClosed()) {
                synchronized (connLock) {
                    if (connecting) { wakePending = false; return; }  // 别人在连，下轮再试
                    connecting = true;
                }
                try {
                    setState(ST_CONNECTING);
                    connectAndListen(false);   // 连上不自动开听
                } finally {
                    synchronized (connLock) { connecting = false; }
                }
            }
            // 2. 随机选一句触发指令（assets 内 TTS 预制 16k mono s16le）
            byte[] pcm = loadWakePhrase(kind);
            if (pcm == null || pcm.length < 1920) { wakePending = false; return; }
            // 3. 开一轮监听，把指令当"用户说话"实时流上去
            setState(ST_LISTENING);
            sendJson(jp(jp(buildMsg("listen"), "state", "start"), "mode", "manual"));
            streamPcmAsOpus(pcm);
            sendJson(jp(buildMsg("listen"), "state", "stop"));
            setState(ST_THINKING);
            // 4. 之后 stt → llm → tts 走正常链路，模型出声叫醒
        } catch (Throwable e) {
            android.util.Log.w(TAG, "云端叫醒失败: " + e);
            setState(ST_IDLE);
            wakePending = false;
        }
    }

    private static final String[] WAKE_PHRASES = {
            "phrase1.pcm", "phrase2.pcm", "phrase3.pcm", "phrase4.pcm",
            "phrase5.pcm", "phrase6.pcm", "phrase7.pcm", "phrase8.pcm",
            "phrase9.pcm", "phrase10.pcm", "phrase11.pcm", "phrase12.pcm",
            "phrase13.pcm", "phrase14.pcm", "phrase15.pcm", "phrase16.pcm"};

    /** 触发指令抽取：kind=snore 呼噜叫醒 16 句 / timer 定时提醒 8 句。
     *  防重复：最近用过的（6 句/4 句）不重抽，模型每次听到不同的触发指令。 */
    private byte[] loadWakePhrase(String kind) {
        boolean isTimer = "timer".equals(kind);
        String[] set = isTimer ? TIMER_PHRASES : WAKE_PHRASES;
        String prefKey = isTimer ? "timer_used" : "phrase_used";
        int keepN = isTimer ? 4 : 6;
        SharedPreferences sp = ctx.getSharedPreferences("xz_memory", Context.MODE_PRIVATE);
        String usedStr = sp.getString(prefKey, "");
        java.util.Set<String> recent = new java.util.HashSet<>(
                java.util.Arrays.asList(usedStr.split(",")));
        int idx;
        int tries = 0;
        do {
            idx = (int) (Math.random() * set.length);
        } while (recent.contains(String.valueOf(idx)) && ++tries < 24);
        // 更新"最近使用"列表（只留最近 keepN 个）
        StringBuilder upd = new StringBuilder(usedStr);
        if (upd.length() > 0) upd.append(',');
        upd.append(idx);
        String[] parts = upd.toString().split(",");
        StringBuilder keep = new StringBuilder();
        for (int i = Math.max(0, parts.length - keepN); i < parts.length; i++) {
            if (keep.length() > 0) keep.append(',');
            keep.append(parts[i]);
        }
        sp.edit().putString(prefKey, keep.toString()).apply();
        android.util.Log.i(TAG, (isTimer ? "定时指令" : "叫醒指令") + " " + set[idx]
                + "（最近用过: " + keep + "）");
        String name = set[idx];
        try {
            java.io.InputStream is = ctx.getAssets().open(name);
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = is.read(b)) > 0) bo.write(b, 0, n);
            is.close();
            return bo.toByteArray();
        } catch (Exception e) {
            android.util.Log.w(TAG, "读取触发指令失败: " + name + " " + e);
            return null;
        }
    }

    /** 16k mono s16le PCM 按帧编码 opus 实时流上去（模拟说话节奏，ASR 需要实时流）。 */
    private void streamPcmAsOpus(byte[] pcm) throws Exception {
        final int frameSamples = IN_RATE * FRAME_MS / 1000;   // 960
        final int frameBytes = frameSamples * 2;              // 1920
        short[] s = new short[frameSamples];
        byte[] out = new byte[1024];
        long frameNs = FRAME_MS * 1_000_000L;
        long next = System.nanoTime();
        for (int off = 0; off + frameBytes <= pcm.length; off += frameBytes) {
            java.nio.ByteBuffer.wrap(pcm, off, frameBytes)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s);
            int m = codec.encode(s, frameSamples, out, out.length);
            if (m > 0) {
                XzWs w = ws;
                if (w == null || w.isClosed()) throw new Exception("WS 已断开");
                w.sendBinary(out, m);
            }
            next += frameNs;
            long d = next - System.nanoTime();
            if (d > 0) Thread.sleep(d / 1_000_000L, (int) (d % 1_000_000L));
        }
    }

    /** 呼噜持续不停时的加强蜂鸣。
     *  跟随模式（startVoiceBeep）：模型语音开口→哔哔开始，语音停→哔哔即停，
     *  次数自然与语音长度一致；不说话就不蜂鸣。
     *  兜底模式（playBeep）：云端迟迟不开口时用，固定连响一阵。 */
    private volatile boolean beeping = false;

    /** 三档强度参数：低=系统提示音（不尖）；中=1.3kHz；最高=1.8kHz。 */
    private void startVoiceBeep() {
        if (beeping) return;
        beeping = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                int lvl = beepIntensity;
                try {
                    if (lvl <= 1) {
                        // 低强度：系统提示音循环，直到语音结束
                        android.media.ToneGenerator tg = new android.media.ToneGenerator(
                                android.media.AudioManager.STREAM_MUSIC, 100);
                        while (beeping) {
                            tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 300);
                            try { Thread.sleep(450); } catch (InterruptedException e) { break; }
                        }
                        tg.release();
                    } else {
                        // 中/最高强度：正弦波循环，音调更高
                        final int SR = 16000;
                        double freq = (lvl == 2) ? 1300.0 : 1800.0;
                        int beepLen = SR / 4;                  // 250ms 响
                        int gapLen = SR * 7 / 20;              // 350ms 停
                        short[] beep = new short[beepLen];
                        for (int i = 0; i < beepLen; i++) {
                            double env = Math.min(1.0, i / 128.0)
                                    * Math.min(1.0, (beepLen - i) / 128.0);
                            beep[i] = (short) (Math.sin(2 * Math.PI * freq * i / SR)
                                    * 26000 * env);
                        }
                        short[] gap = new short[gapLen];
                        android.media.AudioTrack at = new android.media.AudioTrack(
                                android.media.AudioManager.STREAM_MUSIC, SR,
                                android.media.AudioFormat.CHANNEL_OUT_MONO,
                                android.media.AudioFormat.ENCODING_PCM_16BIT,
                                (beepLen + gapLen) * 2 * 2,
                                android.media.AudioTrack.MODE_STREAM);
                        at.play();
                        while (beeping) {
                            at.write(beep, 0, beepLen);
                            at.write(gap, 0, gapLen);
                        }
                        at.stop();
                        at.release();
                    }
                    android.util.Log.i(TAG, "跟随蜂鸣结束（强度档 " + lvl + "）");
                } catch (Throwable e) {
                    android.util.Log.w(TAG, "蜂鸣失败: " + e);
                }
            }
        }, "xz-beep");
        t.setDaemon(true);
        t.start();
    }

    /** 语音结束 → 蜂鸣即停（当前一声放完自然收尾）。 */
    private void stopVoiceBeep() { beeping = false; }

    /** 点震提醒：两短震一组，档位 1/2/3 = 两下/四下/六下。
     *  与蜂鸣同步触发（升级叫醒/定时到点），也用于调档时给体感反馈。
     *  一次性 pattern，放完自停，无需手动取消。 */
    private void playVibe() {
        try {
            Object vs = ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (!(vs instanceof android.os.Vibrator)) {
                android.util.Log.w(TAG, "无振动服务，跳过震动");
                return;
            }
            android.os.Vibrator v = (android.os.Vibrator) vs;
            if (!v.hasVibrator()) {
                android.util.Log.w(TAG, "本机无振动马达，跳过震动");
                return;
            }
            int taps = vibeLevel * 2;                 // 两下一组 × 组数
            int tapMs = vibeStrength == 3 ? 250 : (vibeStrength == 2 ? 150 : 70);  // 低/中/高 单震时长
            long[] pattern = new long[taps * 2];      // 交替：停、震
            for (int i = 0; i < taps; i++) {
                pattern[i * 2] = (i == 0) ? 0 : ((i % 2 == 0) ? 420 : 130); // 组间停 420ms，组内隔 130ms
                pattern[i * 2 + 1] = tapMs;
            }
            v.vibrate(pattern, -1);                   // API25：旧接口一次性放完
            android.util.Log.i(TAG, "点震触发：" + taps + " 下（档" + vibeLevel
                    + "·" + (vibeStrength == 3 ? "高" : vibeStrength == 2 ? "中" : "低") + tapMs + "ms）");
        } catch (Throwable e) {
            android.util.Log.w(TAG, "震动失败: " + e);
        }
    }

    /** 兜底蜂鸣：云端语音没来时单独响一阵（10~15 声），保证升级提醒不丢。 */
    private void playBeep() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    int count = 10 + (int) (Math.random() * 6);   // 10~15 声
                    if (beepIntensity <= 1) {
                        android.media.ToneGenerator tg = new android.media.ToneGenerator(
                                android.media.AudioManager.STREAM_MUSIC, 100);
                        for (int i = 0; i < count; i++) {
                            tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 300);
                            try { Thread.sleep(450); } catch (InterruptedException e) { break; }
                        }
                        tg.release();
                    } else {
                        final int SR = 16000;
                        double freq = (beepIntensity == 2) ? 1300.0 : 1800.0;
                        int beepLen = SR / 4;
                        int gapLen = SR * 7 / 20;
                        short[] beep = new short[beepLen];
                        for (int i = 0; i < beepLen; i++) {
                            double env = Math.min(1.0, i / 128.0)
                                    * Math.min(1.0, (beepLen - i) / 128.0);
                            beep[i] = (short) (Math.sin(2 * Math.PI * freq * i / SR)
                                    * 26000 * env);
                        }
                        short[] gap = new short[gapLen];
                        android.media.AudioTrack at = new android.media.AudioTrack(
                                android.media.AudioManager.STREAM_MUSIC, SR,
                                android.media.AudioFormat.CHANNEL_OUT_MONO,
                                android.media.AudioFormat.ENCODING_PCM_16BIT,
                                (beepLen + gapLen) * 2 * 2,
                                android.media.AudioTrack.MODE_STREAM);
                        at.play();
                        for (int i = 0; i < count; i++) {
                            at.write(beep, 0, beepLen);
                            at.write(gap, 0, gapLen);
                        }
                        at.stop();
                        at.release();
                    }
                    android.util.Log.i(TAG, "兜底蜂鸣 " + count + " 声结束");
                } catch (Throwable e) {
                    android.util.Log.w(TAG, "蜂鸣失败: " + e);
                }
            }
        }, "xz-beep2");
        t.setDaemon(true);
        t.start();
    }

    private String batteryJson() {
        int level = -1;
        boolean charging = false;
        try {
            android.content.IntentFilter f = new android.content.IntentFilter(
                    android.content.Intent.ACTION_BATTERY_CHANGED);
            android.content.Intent i = ctx.registerReceiver(null, f);
            if (i != null) {
                int lv = i.getIntExtra("level", -1);
                int sc = i.getIntExtra("scale", 100);
                if (lv >= 0 && sc > 0) level = lv * 100 / sc;
                int st = i.getIntExtra("status", -1);
                charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                        || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Exception ignore) { }
        return "{\"battery\":{\"level\":" + level + ",\"charging\":" + charging + "}}";
    }

    private void mcpResult(int id, JSONObject result) {
        if (id < 0) return;
        JSONObject payload = new JSONObject();
        try {
            payload.put("jsonrpc", "2.0");
            payload.put("id", id);
            payload.put("result", result);
            sendJson(buildMsg("mcp").put("payload", payload));
        } catch (Exception ignore) { }
    }

    private void mcpError(int id, String msg) {
        if (id < 0) return;
        JSONObject payload = new JSONObject();
        try {
            payload.put("jsonrpc", "2.0");
            payload.put("id", id);
            payload.put("error", new JSONObject().put("code", -32601).put("message", msg));
            sendJson(buildMsg("mcp").put("payload", payload));
        } catch (Exception ignore) { }
    }

    // ================================================================ 音频

    /** 上行录音：AudioRecord 16k mono 60ms/帧 → opus → binary 帧。 */
    private synchronized void startMic() {
        if (micRunning) return;
        // 呼噜守卫正占用麦克风 → 等它让路（≤2 秒，它 100ms 内就会释放）
        long t0 = SystemClockNow();
        while (guardRecording && SystemClockNow() - t0 < 2000L) {
            try { Thread.sleep(20); } catch (InterruptedException e) { break; }
        }
        final int frameSamples = IN_RATE * FRAME_MS / 1000;   // 960
        int minBuf = AudioRecord.getMinBufferSize(IN_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 2, frameSamples * 2 * 4);
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.MIC, IN_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
        } catch (Exception e) {
            handleError("麦克风不可用: " + e);
            return;
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            record = null;
            handleError("麦克风初始化失败（检查录音权限）");
            return;
        }
        micRunning = true;
        record.startRecording();
        micThread = new Thread(new Runnable() {
            @Override public void run() {
                short[] pcm = new short[frameSamples];
                byte[] out = new byte[1024];
                android.media.AudioManager am = (android.media.AudioManager)
                        ctx.getSystemService(Context.AUDIO_SERVICE);
                try { am.setMode(android.media.AudioManager.MODE_IN_COMMUNICATION); }
                catch (Exception ignore) { }
                while (micRunning) {
                    int n = record.read(pcm, 0, frameSamples);
                    if (n < 0) break;
                    if (n < frameSamples) continue;
                    int m = codec.encode(pcm, frameSamples, out, out.length);
                    if (m > 0) {
                        XzWs w = ws;
                        if (w == null || w.isClosed()) break;
                        try { w.sendBinary(out, m); } catch (Exception e) { break; }
                    }
                }
                try { am.setMode(android.media.AudioManager.MODE_NORMAL); }
                catch (Exception ignore) { }
            }
        }, "xz-mic");
        micThread.start();
    }

    private synchronized void stopMic() {
        micRunning = false;
        if (record != null) {
            try {
                if (record.getState() == AudioRecord.STATE_INITIALIZED)
                    record.stop();
            } catch (Exception ignore) { }
            record.release();
            record = null;
        }
    }

    /** 下行播放：独立线程消费队列 → AudioTrack 24k mono 流式。
     *  start/stop 幂等，绝不阻塞 WS 读线程。 */
    private void startSpeaker() {
        stopSpeaker();
        int minBuf = AudioTrack.getMinBufferSize(OUT_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        synchronized (this) {
            track = new AudioTrack(AudioManager.STREAM_MUSIC, OUT_RATE,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, OUT_RATE * FRAME_MS / 1000 * 2 * 8),
                    AudioTrack.MODE_STREAM);
            track.play();
        }
        spkRunning = true;
        synchronized (spkLock) {
            spkQueue.clear();
        }
        spkThread = new Thread(new Runnable() {
            @Override public void run() {
                while (spkRunning) {
                    short[] chunk;
                    synchronized (spkLock) {
                        while (spkRunning && spkQueue.isEmpty()) {
                            try { spkLock.wait(300); } catch (InterruptedException e) { return; }
                        }
                        if (!spkRunning) return;
                        chunk = spkQueue.removeFirst();
                    }
                    AudioTrack t = track;
                    if (t == null) return;
                    try { t.write(chunk, 0, chunk.length); } catch (Throwable ignored) { }
                }
            }
        }, "xz-spk");
        spkThread.start();
    }

    private void stopSpeaker() {
        spkRunning = false;
        synchronized (spkLock) {
            spkQueue.clear();
            spkLock.notifyAll();
        }
        Thread t = spkThread;
        if (t != null) {
            try { t.join(200); } catch (InterruptedException ignored) { }
            spkThread = null;
        }
        synchronized (this) {
            if (track != null) {
                try { track.stop(); } catch (Exception ignore) { }
                track.release();
                track = null;
            }
        }
    }
}
