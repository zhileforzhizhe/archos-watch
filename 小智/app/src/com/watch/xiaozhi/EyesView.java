package com.watch.xiaozhi;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.Choreographer;
import android.view.View;

import java.util.Random;

/** Grok bot 风格灵动眼睛（x.ai/bot 忠实复刻移植，240x240 手表屏）。
 *
 *  渲染管线（对齐 Reproduce-grok-bot-icon 引擎）：
 *   - 25 组眼型 = 48 点环形状模板（GrokEyesData），质心归一
 *   - f 表：状态 → 表情索引集合，按 A 表间隔随机切换
 *   - 逐点插值 morph（指数平滑）= 表情间"融化"变形
 *   - Catmull-Rom 闭合平滑路径（Canvas cubicTo）
 *   - 眨眼：4 段压扁包络（1.0→0.58→0.29→0.125）
 *   - 眼神漂移：m 表间隔 + 各状态振幅
 *   - blob 头部（原版 SVG 路径）+ 白色眼环
 *
 *  会话状态映射：IDLE→idle / CONNECTING,ACTIVATING→loading /
 *   LISTENING→listening / THINKING→thinking / SPEAKING→happy；
 *  服务器 21 种情绪临时覆盖（6 秒后回落会话状态）。 */
final class EyesView extends View {

    // ------------------------------------------------------------ Grok 状态表
    private static final String[] SNAME = {
        "idle", "loading", "listening", "thinking", "happy", "sad", "angry",
        "sleeping", "laughing", "scared", "surprised", "suspicious",
        "confused", "curious", "excited", "proud", "shy", "playful", "bored",
    };
    private static final int S_IDLE = 0, S_LOADING = 1, S_LISTENING = 2,
            S_THINKING = 3, S_HAPPY = 4;
    private static final int S_SLEEPING = 7, S_SUSPICIOUS = 11, S_CURIOUS = 13;

    /** f 表：状态 → 表情索引集合（Grok 引擎原表）。
     *  不做表内随机轮换——每次进入状态/收到情绪时从中取一个（事件驱动） */
    private static final int[][] F = {
        {0, 8},               // idle
        {0, 8},               // loading
        {10, 1, 19},          // listening
        {8, 16, 14, 17, 5},   // thinking
        {2, 11, 17, 19},      // happy
        {4, 13, 22},          // sad
        {7, 16},              // angry
        {13, 22, 4},          // sleeping
        {2, 11, 17},          // laughing
        {3, 21},              // scared
        {3, 21},              // surprised
        {14, 5, 23},          // suspicious
        {14, 5, 8},           // confused
        {3, 21, 0, 15},       // curious
        {2, 17, 21, 3, 11},   // excited
        {15, 8, 2},           // proud
        {0, 24, 13},          // shy
        {2, 17, 11, 8},       // playful
        {4, 22, 0},           // bored
    };
    /** A 表已弃用：表情不随机轮换，只在状态切换/情绪消息时变化（事件驱动） */

    /** A 表：同一状态内定期随机换表情 [min,max] ms（-1=不轮换）。
     *  轮换只在 F[当前状态] 集合内进行 → 每个表情都符合当前情境
     *  （生气等情绪脸只由服务器情绪触发，待机/聆听绝不会出现）。 */
    private static final long[][] A = {
        {4000, 9000},   // idle：安静时偶尔换换
        {-1, -1},       // loading：不轮换
        {2200, 5000},   // listening：听的时候眼神表情常换
        {2000, 4500},   // thinking：想的时候换着花样
        {1800, 4000},   // happy（说话中）
        {3000, 7000},   // sad
        {2500, 5000},   // angry
        {4000, 8000},   // sleeping（守卫睡姿也在集合内换）
        {1800, 4000},   // laughing
        {1500, 3500},   // scared
        {1800, 3500},   // surprised
        {2500, 5500},   // suspicious
        {2500, 5000},   // confused
        {2500, 5500},   // curious
        {2000, 4500},   // excited
        {3000, 6500},   // proud
        {2500, 5500},   // shy
        {2000, 4500},   // playful
        {3500, 7500},   // bored
    };

    /** m 表：眼神漂移间隔 [min,max] ms（-1=不漂移） */
    private static final long[][] M = {
        {6000, 14000}, {-1, -1}, {3000, 7000}, {3500, 7000}, {2500, 5000},
        {4000, 8000}, {3500, 7000}, {-1, -1}, {2500, 5000}, {1200, 3000},
        {1800, 3500}, {4500, 8000}, {2800, 5500}, {2500, 5500}, {2000, 4000},
        {3500, 7000}, {3000, 6000}, {2000, 4500}, {4000, 8000},
    };
    /** 眼神漂移振幅 (ax, ay)，viewBox 单位，随机方向 */
    private static final float[][] GAZE = {
        {0, 0}, {0, 0}, {4.5f, 2.2f}, {11, -6.5f}, {6, 3}, {4, 4},
        {3, 1.8f}, {0, 3}, {6, 3}, {0, 0}, {0, 0}, {8, 2.7f}, {8, 3},
        {8, 4}, {15, 9}, {5, -2}, {8, 3}, {7, 4}, {5, 2},
    };
    /** 小智 21 情绪 → Grok 状态索引（-1=不覆盖） */
    private static int emotionToState(String e) {
        if (e == null) return -1;
        switch (e) {
            case "happy": return 4;
            case "laughing": case "funny": return 8;
            case "sad": case "crying": return 5;
            case "angry": return 6;
            case "loving": case "relaxed": return 4;
            case "embarrassed": return 16;
            case "surprised": return 10;
            case "shocked": case "anxious": return 9;
            case "thinking": return 3;
            case "sleepy": case "drowsy": return 7;
            case "winking": return 17;
            case "cool": case "proud": return 15;
            case "suspicious": return 11;
            case "excited": return 14;
            case "confused": return 12;
            case "curious": return 13;
            case "bored": return 18;
            default: return -1;   // neutral / 未知
        }
    }

    // ------------------------------------------------------------ blob 头路径
    /** 原版 HEAD SVG 路径（229 viewBox）：M 起点 + 12 段三次贝塞尔控制点 */
    private static final float[] HEAD_PTS = {
        228.541f, 114.228f,
        228.541f, 130.133f, 225.184f, 145.994f, 218.738f, 160.534f,
        212.674f, 174.217f, 203.904f, 186.669f, 193.065f, 196.988f,
        155.933f, 232.34f, 99.497f, 238.596f, 55.5255f, 212.24f,
        45.097f, 205.99f, 35.6851f, 198.072f, 27.7451f, 188.866f,
        19.1926f, 178.953f, 12.3686f, 167.569f, 7.65781f, 155.351f,
        2.60712f, 142.264f, 0, 128.257f, 0, 114.228f,
        0, 98.3219f, 3.35751f, 82.4611f, 9.80315f, 67.9215f,
        15.8672f, 54.2382f, 24.6377f, 41.7862f, 35.4767f, 31.4668f,
        72.6081f, -3.88483f, 129.044f, -10.1413f, 173.016f, 16.2153f,
        183.444f, 22.4653f, 192.856f, 30.3829f, 200.796f, 39.5896f,
        209.349f, 49.5018f, 216.173f, 60.8859f, 220.883f, 73.1037f,
        225.934f, 86.1906f, 228.541f, 100.198f, 228.541f, 114.228f,
    };

    // ------------------------------------------------------------ 运行时状态
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Path headPath = new Path();
    private final Random rnd = new Random();
    private boolean headBuilt = false;

    private int sessionState = S_IDLE;      // 会话驱动状态
    private int emotionState = -1;          // 情绪覆盖状态
    private long emotionUntil = 0;          // 情绪覆盖截止（elapsedRealtime）

    private int exprIdx = 0;                // 当前表情索引（事件驱动：状态/情绪变化时切换）
    private long nextExprAt = 0;            // 下次同状态内表情轮换（A 表）
    private long nextGazeAt = 0;            // 下次眼神漂移
    private long nextBlinkAt = 0;           // 下次眨眼
    private long blinkStart = -1;           // 眨眼开始（-1=非眨眼）

    // 守卫模式专属待机动画：半闭眼打盹（睡姿），每隔几秒睁眼"瞄一下"表示还在盯
    private boolean guardMode = false;
    private boolean peeking = false;        // 正在睁眼瞄
    private long peekUntil = 0;             // 本次瞄的截止
    private long nextPeekAt = 0;            // 下次开瞄

    private int frameGen = 0;               // 帧环代号：旧的自动退出，永远只有一个环
    private boolean paused = false;         // 熄屏暂停：不再排帧/更新/重绘，零计算

    /** 当前渲染环（2 眼 x 96 坐标，viewBox 单位，质心系） */
    private final float[][] ring = new float[2][GrokEyesData.PTS * 2];
    /** 当前眼心（相对 HEAD_C，viewBox 单位） */
    private final float[] eyeC = new float[4];
    private float gazeX = 0, gazeY = 0;     // 当前眼神偏移
    private float gazeTX = 0, gazeTY = 0;   // 目标

    private long lastFrame = 0;

    public EyesView(Context ctx) {
        super(ctx);
        fill.setColor(Color.WHITE);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFF0A0C10);          // 头部近黑（用户要求暗到黑色）
        stroke.setColor(0xFF1C212B);        // 描边也压暗，仅隐约勾出轮廓
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2f);
        stroke.setAntiAlias(true);
        // 初始环 = 表情 0
        for (int e = 0; e < 2; e++) {
            System.arraycopy(GrokEyesData.RING[0][e], 0, ring[e], 0, ring[e].length);
        }
        System.arraycopy(GrokEyesData.EYE_C, 0, eyeC, 0, 4);
    }

    // ------------------------------------------------------------ 对外接口

    void setState(int s) {
        int ns;
        switch (s) {
            case XzEngine.ST_CONNECTING:
            case XzEngine.ST_ACTIVATING: ns = S_LOADING; break;
            case XzEngine.ST_LISTENING:  ns = S_LISTENING; break;
            case XzEngine.ST_THINKING:   ns = S_THINKING; break;
            case XzEngine.ST_SPEAKING:   ns = S_HAPPY; break;
            default:                     ns = S_IDLE; break;
        }
        if (ns != sessionState) {
            sessionState = ns;
            applyExpression();          // 状态变化 → 换表情（事件驱动）
        }
    }

    void setMood(String emotion) {
        int idx = emotionToState(emotion);
        if (idx >= 0) {
            emotionState = idx;
            emotionUntil = android.os.SystemClock.elapsedRealtime() + 8000;
            applyExpression();          // 情绪消息 → 立即换表情
        }
    }

    /** 守卫模式开关：待机时进入专属"睡姿"动画——半闭眼打盹，
     *  每隔几秒睁开眼"瞄一下"（表示还在盯着环境）；
     *  开启瞬间先给个好奇张望的反应，再进入睡姿。 */
    void setGuard(boolean on) {
        if (guardMode == on) return;
        guardMode = on;
        peeking = false;
        long now = android.os.SystemClock.elapsedRealtime();
        if (on) {
            nextPeekAt = now + 4500 + rnd.nextInt(5000);
            emotionState = S_CURIOUS;          // 开启反应：好奇地张望一圈
            emotionUntil = now + 2200;
        }
        applyExpression();
    }

    /** 熄屏暂停/恢复表情动画：暂停时不排帧、不更新、不重绘（零计算）。 */
    void setPaused(boolean p) {
        paused = p;
        if (!p) scheduleFrame();
    }

    /** 当前生效的 Grok 状态 */
    private int activeState() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (emotionState >= 0 && now < emotionUntil)
            return emotionState;
        // 守卫待机专属：睡姿 ↔ 瞄一眼
        if (guardMode && sessionState == S_IDLE)
            return peeking ? S_SUSPICIOUS : S_SLEEPING;
        return sessionState;
    }

    /** 事件驱动选表情：从当前状态的集合中取一个（进入状态/情绪时调用）。 */
    private void applyExpression() {
        int[] set = F[activeState()];
        exprIdx = set[rnd.nextInt(set.length)];
    }

    /** 轮换选表情：同一状态集合内换一个**不同的**（保证看得见变化）。 */
    private void rotateExpression() {
        int[] set = F[activeState()];
        if (set.length == 1) { exprIdx = set[0]; return; }
        int idx = exprIdx;
        while (idx == exprIdx) idx = set[rnd.nextInt(set.length)];
        exprIdx = idx;
    }

    // ------------------------------------------------------------ 帧驱动

    /** 帧环：每次调度发新代号，旧环下一帧自动退出——永远只有一个活跃环。
     *  paused（熄屏）或不可见时不排帧、不更新、不重绘 = 零计算。 */
    private void scheduleFrame() {
        frameGen++;
        final int gen = frameGen;
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            private long lastScheduled = 0L;
            @Override public void doFrame(long time) {
                if (gen != frameGen || paused || getVisibility() != VISIBLE) return;
                if (lastScheduled != 0L && time - lastScheduled < 33_000_000L) {
                    Choreographer.getInstance().postFrameCallback(this);   // 限 ~30fps
                    return;
                }
                lastScheduled = time;
                if (lastFrame == 0L) lastFrame = time;
                float dt = Math.min((time - lastFrame) / 1e9f, 0.1f);
                lastFrame = time;
                update(dt);
                invalidate();
                Choreographer.getInstance().postFrameCallback(this);
            }
        });
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        scheduleFrame();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE && !paused) scheduleFrame();   // 重新可见 → 重启帧环
    }

    private void update(float dt) {
        long now = android.os.SystemClock.elapsedRealtime();

        // ---- 情绪过期 → 回落会话状态表情（事件驱动，不随机轮换）----
        if (emotionState >= 0 && now > emotionUntil) {
            emotionState = -1;
            applyExpression();
        }
        int st = activeState();

        // ---- 守卫待机动画：睡姿 ↔ 每隔几秒睁眼瞄一下（还在盯着）----
        if (guardMode && sessionState == S_IDLE && emotionState < 0) {
            if (peeking) {
                if (now > peekUntil) {
                    peeking = false;
                    nextPeekAt = now + 6000 + rnd.nextInt(9000);
                    applyExpression();
                }
            } else if (now > nextPeekAt) {
                peeking = true;
                peekUntil = now + 1300 + rnd.nextInt(900);
                applyExpression();
            }
        }

        // ---- 同状态内表情轮换（A 表）：只在该状态的情境集合里换，更活但不出戏 ----
        if (st >= 0 && st < A.length) {
            long[] a = A[st];
            if (a[0] >= 0 && now > nextExprAt) {
                rotateExpression();
                nextExprAt = now + a[0] + (long) (rnd.nextDouble() * (a[1] - a[0]));
            }
        }

        // ---- 眼神漂移（m 表 + 振幅）----
        long[] m = M[st];
        if (m[0] >= 0 && now > nextGazeAt) {
            float ax = GAZE[st][0], ay = GAZE[st][1];
            gazeTX = (float) ((rnd.nextDouble() * 2 - 1) * ax);
            gazeTY = (float) ((rnd.nextDouble() * 2 - 1) * ay);
            nextGazeAt = now + m[0] + (long) (rnd.nextDouble() * (m[1] - m[0]));
        } else if (m[0] < 0) {
            gazeTX = 0;
            gazeTY = 0;
        }
        float gk = Math.min(1f, dt * 6f);
        gazeX += (gazeTX - gazeX) * gk;
        gazeY += (gazeTY - gazeY) * gk;

        // ---- 眨眼（4 段压扁，sin² 包络最低 0.125 = 原版 6/48）----
        if (blinkStart < 0 && now > nextBlinkAt && st != S_HAPPY && st != S_LOADING
                && st != S_SLEEPING) {   // 睡姿已半闭眼，不再眨
            blinkStart = now;
        }
        if (blinkStart >= 0 && now - blinkStart > 240) {
            blinkStart = -1;
            nextBlinkAt = now + 3500 + rnd.nextInt(3500);
        }

        // ---- 逐点 morph（指数平滑 k=8/s）----
        float k = 1f - (float) Math.exp(-8f * dt);
        for (int e = 0; e < 2; e++) {
            float[] tgt = GrokEyesData.RING[exprIdx][e];
            float[] cur = ring[e];
            for (int i = 0; i < cur.length; i++)
                cur[i] += (tgt[i] - cur[i]) * k;
        }
        // 眼心跟随表情
        float ec0 = GrokEyesData.EYE_C[exprIdx * 4],
              ec1 = GrokEyesData.EYE_C[exprIdx * 4 + 1],
              ec2 = GrokEyesData.EYE_C[exprIdx * 4 + 2],
              ec3 = GrokEyesData.EYE_C[exprIdx * 4 + 3];
        eyeC[0] += (ec0 - eyeC[0]) * k;
        eyeC[1] += (ec1 - eyeC[1]) * k;
        eyeC[2] += (ec2 - eyeC[2]) * k;
        eyeC[3] += (ec3 - eyeC[3]) * k;
    }

    // ------------------------------------------------------------ 绘制

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        // 头部：blob 铺 ~88% 短边，中心略上移给字幕留空间
        float scale = Math.min(w, h) * 0.88f / 229f;
        float cx = w / 2f, cy = h / 2f - h * 0.02f;

        if (!headBuilt) {
            headPath.moveTo(cx + (HEAD_PTS[0] - GrokEyesData.HEAD_C) * scale,
                            cy + (HEAD_PTS[1] - GrokEyesData.HEAD_C) * scale);
            for (int i = 2; i < HEAD_PTS.length; i += 6) {
                headPath.cubicTo(
                    cx + (HEAD_PTS[i] - GrokEyesData.HEAD_C) * scale,
                    cy + (HEAD_PTS[i + 1] - GrokEyesData.HEAD_C) * scale,
                    cx + (HEAD_PTS[i + 2] - GrokEyesData.HEAD_C) * scale,
                    cy + (HEAD_PTS[i + 3] - GrokEyesData.HEAD_C) * scale,
                    cx + (HEAD_PTS[i + 4] - GrokEyesData.HEAD_C) * scale,
                    cy + (HEAD_PTS[i + 5] - GrokEyesData.HEAD_C) * scale);
            }
            headPath.close();
            headBuilt = true;
        }

        // 头底色（近黑）+ 极淡描边
        fill.setColor(0xFF0A0C10);
        c.drawPath(headPath, fill);
        stroke.setStrokeWidth(Math.max(1.5f, scale * 2f));
        c.drawPath(headPath, stroke);

        // 眨眼 scaleY
        float blinkS = 1f;
        if (blinkStart >= 0) {
            float p = (android.os.SystemClock.elapsedRealtime() - blinkStart) / 240f;
            float s = (float) Math.sin(Math.PI * Math.min(1f, Math.max(0f, p)));
            blinkS = 1f - 0.875f * s * s;   // 最低 0.125
        }

        // 双眼：Catmull-Rom 闭合平滑路径
        fill.setColor(Color.WHITE);
        for (int e = 0; e < 2; e++) {
            drawRing(c, e, cx, cy, scale, blinkS);
        }
    }

    /** 单眼：环点 → 屏幕坐标（眼心+眼神+眨眼缩放）→ 平滑闭合路径 */
    private void drawRing(Canvas cv, int e, float cx, float cy, float scale, float blinkS) {
        float[] r = ring[e];
        int n = GrokEyesData.PTS;
        float ex = cx + (eyeC[e * 2] + gazeX) * scale;
        float ey = cy + (eyeC[e * 2 + 1] + gazeY) * scale;

        // 变换到屏幕坐标（y 乘眨眼缩放）
        float[] px = new float[n], py = new float[n];
        for (int i = 0; i < n; i++) {
            px[i] = ex + r[i * 2] * scale;
            py[i] = ey + r[i * 2 + 1] * scale * blinkS;
        }

        // Catmull-Rom 闭合：对每点 p1，c1 = p1 + (p2-p0)/6，c2 = p2 - (p3-p1)/6
        path.reset();
        path.moveTo(px[0], py[0]);
        for (int i = 0; i < n; i++) {
            int i0 = (i - 1 + n) % n, i1 = i, i2 = (i + 1) % n, i3 = (i + 2) % n;
            float c1x = px[i1] + (px[i2] - px[i0]) / 6f;
            float c1y = py[i1] + (py[i2] - py[i0]) / 6f;
            float c2x = px[i2] - (px[i3] - px[i1]) / 6f;
            float c2y = py[i2] - (py[i3] - py[i1]) / 6f;
            path.cubicTo(c1x, c1y, c2x, c2y, px[i2], py[i2]);
        }
        path.close();
        cv.drawPath(path, fill);
    }
}
