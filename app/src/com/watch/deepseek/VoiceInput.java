package com.watch.deepseek;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 语音输入（DeepSeek App 同款功能的移植版）：
 *  AudioRecord 16k/mono/16bit → libopus 定点软编码（20ms/包）→ ASR WebSocket。
 *  仅官方模式可用（复用 userToken）。生命周期：
 *    start() 录音 → stop() 结束并识别 → CB.onResult 回文字
 *    cancel() 随时放弃（发 finish/cancel，不回调结果）。 */
public final class VoiceInput {

    public interface CB {
        void onState(String state);   // 阶段提示（连接/聆听/识别中）
        void onResult(String text);   // 识别成功
        void onError(String msg);     // 失败
    }

    private static final int SAMPLE_RATE = 16000;
    private static final int FRAME_SAMPLES = 320;   // 20ms（服务器实测格式）
    private static final int BITRATE = 32000;       // 实测 32k 识别准确
    private static final int COMPLEXITY = 4;        // 手表 CPU 留余量
    private static final long MAX_MS = 60000;       // 最长 60 秒自动截断

    private final Context ctx;
    private final CB cb;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile boolean running = false;
    private volatile boolean stopRequested = false;
    private volatile boolean cancelRequested = false;
    private volatile AudioRecord recRef;

    public VoiceInput(Context ctx, CB cb) {
        this.ctx = ctx.getApplicationContext();
        this.cb = cb;
    }

    public boolean isRunning() { return running; }

    /** 开始录音。前置条件（token/权限/so）由调用方检查。 */
    public boolean start() {
        if (running) return false;
        if (!OpusEncoder.loadLib()) { postError("语音组件加载失败"); return false; }
        String token = ChatStore.getUserToken(ctx);
        if (token.length() == 0) { postError("官方模式未登录，语音不可用"); return false; }
        running = true;
        stopRequested = cancelRequested = false;
        new Thread(new Runnable() {
            @Override public void run() { worker(token); }
        }, "voice-in").start();
        return true;
    }

    /** 结束录音并识别 */
    public void stop() { stopRequested = true; nudgeRecorder(); }

    /** 放弃本次识别 */
    public void cancel() { cancelRequested = true; stopRequested = true; nudgeRecorder(); }

    private void nudgeRecorder() {
        AudioRecord r = recRef;
        if (r != null) {
            try { r.stop(); } catch (IllegalStateException ignored) { }
        }
    }

    // ---------------------------------------------------------------- worker

    private void worker(String token) {
        AudioRecord rec = null;
        OpusEncoder enc = null;
        AsrClient ws = null;
        try {
            // ---- opus 编码器 ----
            enc = new OpusEncoder();
            if (!enc.init(SAMPLE_RATE, 1, OpusEncoder.APPLICATION_VOIP, BITRATE, COMPLEXITY))
                throw new IllegalStateException("opus 初始化失败");

            // ---- 麦克风 ----
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf < 3200) minBuf = 3200;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED)
                throw new IllegalStateException("麦克风初始化失败（检查录音权限）");
            recRef = rec;

            // ---- WS 连接 ----
            postState("连接语音服务…");
            final CountDownLatch startLatch = new CountDownLatch(1);
            final CountDownLatch endLatch = new CountDownLatch(1);
            final boolean[] gotStart = {false};
            final String[] resultText = {""};
            final int[] endCode = {-1};
            final String[] endMsg = {""};
            ws = new AsrClient(new AsrClient.Listener() {
                @Override public void onText(String s) {
                    try {
                        JSONObject o = new JSONObject(s);
                        String t = o.optString("type", "");
                        if ("start".equals(t)) { gotStart[0] = true; startLatch.countDown(); }
                        else if ("result".equals(t)) resultText[0] = o.optString("result", "");
                        else if ("end".equals(t)) {
                            endCode[0] = o.optInt("code", -1);
                            endMsg[0] = o.optString("msg", "");
                            endLatch.countDown();
                        }
                        // ack 忽略
                    } catch (Exception ignored) { }
                }
                @Override public void onClosed() { startLatch.countDown(); endLatch.countDown(); }
                @Override public void onError(String m) { startLatch.countDown(); endLatch.countDown(); }
            });
            ws.connect(token, "opus", "auto");
            if (!startLatch.await(10, TimeUnit.SECONDS) || !gotStart[0]) {
                if (cancelRequested) { finishQuiet(); return; }
                throw new IllegalStateException("语音服务未响应，稍后再试");
            }

            // ---- 录音循环：read → opus → WS ----
            postState("聆听中…");
            rec.startRecording();
            short[] pcm = new short[FRAME_SAMPLES];
            byte[] out = new byte[400];
            long t0 = SystemClock.elapsedRealtime();
            while (!stopRequested) {
                int n;
                try { n = rec.read(pcm, 0, FRAME_SAMPLES); }
                catch (IllegalStateException e) { break; }
                if (n <= 0) {
                    if (stopRequested) break;
                    SystemClock.sleep(10);
                    continue;
                }
                int len = enc.encode(pcm, n, out, out.length);
                if (len > 0) ws.sendAudio(out, len);
                if (SystemClock.elapsedRealtime() - t0 > MAX_MS) break;
            }
            try { rec.stop(); } catch (IllegalStateException ignored) { }
            recRef = null;

            // ---- 结束事件 ----
            if (cancelRequested) { finishQuiet(); return; }
            postState("识别中…");
            ws.sendText("{\"type\":\"finish\",\"finish_reason\":\"done\"}");
            if (!endLatch.await(30, TimeUnit.SECONDS)) {
                postError("识别超时，请重试");
                return;
            }
            if (endCode[0] == 0) {
                String text = resultText[0].trim();
                if (text.length() > 0) postResult(text);
                else postError("未识别到内容");
            } else {
                postError("识别失败：" + (endMsg[0].length() > 0 ? endMsg[0] : ("code " + endCode[0])));
            }
        } catch (Throwable t) {
            android.util.Log.e("VoiceInput", "worker 异常", t);
            if (!cancelRequested) postError(t.getMessage() == null ? t.toString() : t.getMessage());
        } finally {
            recRef = null;
            if (ws != null) ws.close();
            if (enc != null) enc.release();
            if (rec != null) rec.release();
            running = false;
        }
    }

    private void finishQuiet() { }

    private void postState(final String s) {
        ui.post(new Runnable() { @Override public void run() { cb.onState(s); } });
    }

    private void postResult(final String s) {
        ui.post(new Runnable() { @Override public void run() { cb.onResult(s); } });
    }

    private void postError(final String s) {
        android.util.Log.e("VoiceInput", "错误: " + s);
        ui.post(new Runnable() { @Override public void run() { cb.onError(s); } });
    }
}
