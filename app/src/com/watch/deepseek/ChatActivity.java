package com.watch.deepseek;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** 主界面：聊天 + 拍照入口 + 语音输入，适配 240x240 圆屏 */
public class ChatActivity extends Activity {

    private static final String TAG = "WatchDS";
    private static final int REQ_CAMERA    = 1;
    private static final int REQ_PERM_CAM  = 2;
    private static final int REQ_PERM_SD   = 3;
    private static final int REQ_PERM_MIC  = 4;

    private LinearLayout msgsBox;
    private ScrollView scroll;
    private EditText input;
    private TextView micBtn;          // 输入框右侧：语音按钮（DeepSeek App 同款交互）
    private TextView clearBtn;        // v1.8.5：语音按钮左侧：红色清空按钮（清输入框内容）

    private VoiceInput voice;
    private String savedInputText = "";   // 录音期间暂存输入框原有文字

    private TextView busyBubble;      // 流式回复中的气泡
    private StringBuilder busyText;
    private boolean welcomeShown = false;
    private FrameLayout rootLayer;    // 根容器（拍照提问选择层挂载用）
    private View photoPicker;         // 拍照后的提问选择层（非 null 时屏蔽三连击进设置）

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** v1.9.1：字体缩放辅助——所有文字大小经 sz() 乘以用户设置的比例 */
    private float fsc() { return ChatStore.getFontScale(this); }

    private void sz(TextView t, float base) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, base * fsc());
    }

    /** v1.9.1：记录创建时的字体比例，设置里改后返回本页自动重建生效 */
    private float lastFontScale = 1.0f;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ChatStore.applyOrientationLock(this);   // v1.8.2：方向锁定（防陀螺仪乱转）
        hideSystemBars();
        buildUi();

        // 拉起侧键连击监听服务（开机自启兜底，这里再拉一次保证装完/升级后立即生效）
        startService(new Intent(this, QuickButtonService.class));

        // v1.8.9 修 nophoto：photo_ready 路径下 pendingPhoto 会被下面
        // loadCurrentSession→loadSessionIntoMemory 清掉（实测 dbgphoto=nophoto），
        // 先暂存、加载会话后恢复，末尾 handlePhotoReady 才能弹提问选择层
        boolean photoReady = getIntent() != null
                && getIntent().getBooleanExtra("photo_ready", false);
        byte[] stashPhoto = photoReady ? ChatStore.pendingPhoto : null;

        // 加载当前会话（本地多会话），有历史则重建消息视图
        ChatStore.loadCurrentSession(this);
        if (photoReady && stashPhoto != null) ChatStore.pendingPhoto = stashPhoto;
        lastSessionVersion = ChatStore.sessionVersion;
        if (!ChatStore.history.isEmpty()) rebuildFromHistory();
        watchOngoingReply();   // v1.9.2：进程内回复进行中（重进）则盯到完成

        // token 为空时，尝试读 /sdcard/watchai.conf
        if (ChatStore.getUserToken(this).length() == 0) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                if (ChatStore.tryLoadFromSdcard(this)) toast("已从 watchai.conf 读取 Token");
            } else {
                requestPermissions(
                        new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_PERM_SD);
            }
        }
        if (ChatStore.getUserToken(this).length() == 0
                && ChatStore.history.isEmpty()) {
            addBubble("assistant",
                    "我是 DeepSeek，已适配手表。\n\n"
                            + "· 屏幕上快速连点 3 下进设置\n"
                            + "· 侧键连击 2/4 下触发快捷功能\n"
                            + "· 首次使用请进设置登录官方账号");
            welcomeShown = true;
        }
        handleAutoVoice(getIntent());
        handleDebugSend(getIntent());   // TODO 调试，正式版删
        handlePhotoReady(getIntent());
        lastFontScale = ChatStore.getFontScale(this);   // v1.9.1
    }

    /** 会话在设置页被切换/新建/删除后，返回本页时重建消息视图 */
    private int lastSessionVersion = 0;

    @Override protected void onResume() {
        super.onResume();
        ChatStore.applyOrientationLock(this);   // 设置里切换后返回即生效
        // v1.9.1：设置里改了字体大小 → 返回聊天页自动重建生效
        if (Math.abs(ChatStore.getFontScale(this) - lastFontScale) > 0.001f) {
            recreate();
            return;
        }
        if (lastSessionVersion != ChatStore.sessionVersion) {
            lastSessionVersion = ChatStore.sessionVersion;
            rebuildFromHistory();
        }
        watchOngoingReply();   // v1.9.2：回复在后台进行中则盯到完成
    }

    @Override protected void onPause() {
        super.onPause();
        msgsBox.removeCallbacks(replyWatch);   // v1.9.2：停轮询，回来再续
    }

    /** 按内存 history 重建全部消息气泡 */
    private void rebuildFromHistory() {
        msgsBox.removeAllViews();
        welcomeShown = false;
        busyBubble = null;
        busyText = null;
        for (ChatStore.Msg m : ChatStore.history) {
            if ("user".equals(m.role)) addUserViews(m);
            else addBubble("assistant", m.text == null ? "" : m.text);
        }
        busyPlaceholder = null;
        scrollDown();
    }

    // ---------------- 跨界面回复监听（v1.9.2） ----------------

    /** 回复在别的界面实例进行中（退出重进/熄屏回来）：显示占位气泡并轮询，
     *  后台线程答完落盘后自动重建显示出完整回复 */
    private TextView busyPlaceholder = null;

    private final Runnable replyWatch = new Runnable() {
        @Override public void run() {
            if (ChatStore.busy) {
                if (busyPlaceholder != null) busyPlaceholder.setText("回复中…");
                msgsBox.postDelayed(this, 1500);
            } else {
                lastSessionVersion = ChatStore.sessionVersion;
                rebuildFromHistory();
            }
        }
    };

    private void watchOngoingReply() {
        if (!ChatStore.busy || busyBubble != null) return;   // 本实例流式已有气泡
        if (busyPlaceholder == null) {
            busyPlaceholder = addBubble("assistant", "回复中…");
            scrollDown();
        }
        msgsBox.removeCallbacks(replyWatch);
        msgsBox.postDelayed(replyWatch, 1500);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handleAutoVoice(i);
        handleDebugSend(i);   // TODO 调试，正式版删
        handlePhotoReady(i);
    }

    /** 快捷按钮「语音输入」入口：带 auto_voice 打开本页时自动开始录音 */
    private void handleAutoVoice(Intent i) {
        if (i == null || !i.getBooleanExtra("auto_voice", false)) return;
        // 稍等布局/焦点稳定再启动，避免和窗口首帧打架
        input.postDelayed(new Runnable() {
            @Override public void run() {
                if (voice == null || !voice.isRunning()) toggleVoice();
            }
        }, 300);
    }

    /** TODO v1.9.2 临时调试：adb 无法直接输文字，用 extra 触发一条测试消息，正式版删 */
    private void handleDebugSend(Intent i) {
        if (i == null || !i.getBooleanExtra("debug_send", false)) return;
        i.removeExtra("debug_send");
        if (ChatStore.busy) return;
        final String q = i.getStringExtra("debug_q");
        input.postDelayed(new Runnable() {
            @Override public void run() {
                input.setText(q == null || q.length() == 0 ? "用一句话介绍你自己" : q);
                doSend();
            }
        }, 400);
    }

    /** v1.8.8：独立打开的相机确认后带图跳回本页（photo_ready）→ 弹提问选择层。
     *  原来独立相机 setResult+finish 没有父界面，直接掉回桌面（被当成闪退） */
    private void handlePhotoReady(Intent i) {
        dbg("enter");
        if (i == null || !i.getBooleanExtra("photo_ready", false)) { dbg("noextra"); return; }
        i.removeExtra("photo_ready");
        if (ChatStore.pendingPhoto == null) { dbg("nophoto"); return; }
        dbg("photo");
        input.postDelayed(new Runnable() {
            @Override public void run() {
                if (photoPicker != null || ChatStore.pendingPhoto == null) { dbg("busy"); return; }
                if (ChatStore.hasPhotoPrompts(ChatActivity.this)) { dbg("show"); showPhotoPicker(); }
                else { dbg("send"); doSend(); }
            }
        }, 300);
    }

    /** 临时调试：写 watch.dbgphoto 属性标记（SELinux Permissive，免 root） */
    private void dbg(String s) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            sp.getMethod("set", String.class, String.class).invoke(null, "watch.dbgphoto", s);
        } catch (Throwable ignore) { }
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    // ---------------------------------------------------------------- UI

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        // 抢占初始焦点：EditText 不自动聚焦，一进 app 不弹输入法（打字概率小，
        // 需要时点输入框即可唤出）
        root.setFocusableInTouchMode(true);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        // 方屏：四角可见，无需圆屏安全区
        col.setPadding(dp(14), dp(10), dp(14), dp(10));
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // 无顶栏：整屏留给消息输出，设置入口为消息区三连击（见 dispatchTouchEvent）

        // 消息区
        scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        msgsBox = new LinearLayout(this);
        msgsBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(msgsBox, new LinearLayout.LayoutParams(-1, -2));
        col.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 输入行：窄输入框（打字概率小）+ 宽麦克风（语音主入口，平面图标）
        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        input = new EditText(this);
        sz(input, 13);
        input.setTextColor(0xFFFFFFFF);
        input.setHint("询问…");
        input.setSingleLine();
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setPadding(dp(10), 0, dp(10), 0);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF1B1B22);
        g.setCornerRadius(dp(22));
        input.setBackground(g);
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent ev) {
                if (actionId == EditorInfo.IME_ACTION_SEND) { doSend(); return true; }
                return false;
            }
        });
        inputRow.addView(input, new LinearLayout.LayoutParams(0, dp(44), 1f));

        // v1.8.5：红色 ✕ 清空按钮，位于语音按钮左侧，与输入框/语音按钮同占比（各占 1/3）
        clearBtn = new TextView(this);
        sz(clearBtn, 16);
        clearBtn.setTextColor(0xFFFFFFFF);
        clearBtn.setText("✕");
        clearBtn.setGravity(Gravity.CENTER);
        GradientDrawable cg = new GradientDrawable();
        cg.setColor(0xFFC62828);          // 红色
        cg.setCornerRadius(dp(22));
        clearBtn.setBackground(cg);
        clearBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                input.setText("");
                input.requestFocus();
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        clp.leftMargin = dp(5);
        inputRow.addView(clearBtn, clp);

        micBtn = new TextView(this);
        sz(micBtn, 14);
        micBtn.setTextColor(0xFFFFFFFF);
        micBtn.setGravity(Gravity.CENTER);
        micBtn.setCompoundDrawablePadding(dp(4));
        setMicRecording(false);
        micBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleVoice(); }
        });
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(0, dp(44), 1f);
        ml.leftMargin = dp(5);
        inputRow.addView(micBtn, ml);
        LinearLayout.LayoutParams irl = new LinearLayout.LayoutParams(-1, dp(44));
        irl.topMargin = dp(5);
        col.addView(inputRow, irl);

        // 按钮行：拍照 / 发送，半宽大按钮（好按）
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2);
        rl.topMargin = dp(5);
        row.setLayoutParams(rl);

        View camBtn = bigBtn("拍照", 0x33FFFFFF, 0xFFE8EAF0, false);
        camBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openCamera(); }
        });
        row.addView(camBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));

        View sendBtn = bigBtn("发送", 0xFF4D6BFE, 0xFFFFFFFF, true);
        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doSend(); }
        });
        LinearLayout.LayoutParams sdl = new LinearLayout.LayoutParams(0, dp(48), 1f);
        sdl.leftMargin = dp(8);
        row.addView(sendBtn, sdl);
        col.addView(row);

        rootLayer = root;
        setContentView(root);
    }

    /** 大按钮：整块热区、居中文字（手表上好按） */
    private View bigBtn(String text, int bg, int fg, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        sz(t, 15);
        t.setTextColor(fg);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(24));
        t.setBackground(g);
        return t;
    }

    /** 新增一个消息气泡，返回 TextView */
    private TextView addBubble(String role, String text) {
        android.util.Log.d(TAG, "addBubble fsc=" + fsc());   // TODO v1.9.2 调试，正式版清
        TextView tv = new TextView(this);
        sz(tv, 12);
        tv.setLineSpacing(0, 1.08f);
        GradientDrawable g = new GradientDrawable();
        boolean user = "user".equals(role);
        if (user) { g.setColor(0xFF4D6BFE); tv.setTextColor(0xFFFFFFFF); }
        else      { g.setColor(0xFF1E1E26); tv.setTextColor(0xFFE8EAF0); }
        g.setCornerRadius(dp(10));
        tv.setBackground(g);
        int ph = dp(9), pv = dp(6);
        tv.setPadding(ph, pv, ph, pv);
        tv.setText(text);
        // v1.9.2：回复（assistant）气泡占满整行宽度，最大化显示内容；
        // 用户气泡保持右侧自适应宽度
        LinearLayout.LayoutParams lp;
        if (user) {
            tv.setMaxWidth(dp(190));
            lp = new LinearLayout.LayoutParams(-2, -2);
            lp.gravity = Gravity.RIGHT;
        } else {
            lp = new LinearLayout.LayoutParams(-1, -2);
        }
        lp.topMargin = dp(5);
        msgsBox.addView(tv, lp);
        scrollDown();
        return tv;
    }

    /** 用户消息视图：可选缩略图 + 气泡 */
    private void addUserViews(ChatStore.Msg m) {
        if (m.photo != null) {
            Bitmap thumb = decodeThumb(m.photo, 128);
            if (thumb != null) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(thumb);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View view, Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(10));
                    }
                });
                iv.setClipToOutline(true);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(56));
                lp.gravity = Gravity.RIGHT;
                lp.topMargin = dp(6);
                msgsBox.addView(iv, lp);
            }
        }
        String label = ChatStore.DEFAULT_VISION_PROMPT.equals(m.text) ? "识别图片" : m.text;
        addBubble("user", label);
    }

    private Bitmap decodeThumb(byte[] data, int target) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= target) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o2);
        } catch (Exception e) {
            return null;
        }
    }

    private void scrollDown() {
        scroll.post(new Runnable() {
            @Override public void run() { scroll.fullScroll(ScrollView.FOCUS_DOWN); }
        });
    }

    // ---------------------------------------------------------------- 三连击进设置

    private long lastTapAt = 0L;
    private int tapCount = 0;

    /** 消息区快速连点 3 下进设置（无顶栏后的设置入口）。
     *  v1.9.2：判定窗口 700ms → 300ms，必须真正快速的连续三击才触发，防误触。
     *  只统计落在消息区（ScrollView）内的点按。 */
    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (photoPicker != null) return super.dispatchTouchEvent(ev);   // 提问选择层期间屏蔽三连击
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            Rect hit = new Rect();
            scroll.getHitRect(hit);
            if (hit.contains((int) ev.getX(), (int) ev.getY())) {
                long now = SystemClock.uptimeMillis();
                if (now - lastTapAt > 300L) tapCount = 0;
                lastTapAt = now;
                if (++tapCount >= 3) {
                    tapCount = 0;
                    android.util.Log.d(TAG, "tripleTap -> settings");
                    startActivity(new Intent(this, SettingsActivity.class));
                } else {
                    android.util.Log.d(TAG, "tripleTap count=" + tapCount
                            + " x=" + (int) ev.getX() + " y=" + (int) ev.getY());
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    // ---------------------------------------------------------------- 交互

    private void doSend() {
        String text = input.getText().toString().trim();
        byte[] photo = ChatStore.pendingPhoto;
        if (photo == null && text.length() == 0) return;
        if (ChatStore.busy) { toast("请等待回复完成"); return; }
        if (ChatStore.getUserToken(this).length() == 0) {
            toast("未登录，请先在设置登录账号");
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }
        input.setText("");
        ChatStore.pendingPhoto = null;
        if (welcomeShown) { msgsBox.removeAllViews(); welcomeShown = false; }
        if (photo != null && text.length() == 0) text = ChatStore.DEFAULT_VISION_PROMPT;

        ChatStore.Msg m = new ChatStore.Msg("user", text);
        m.photo = photo;
        for (ChatStore.Msg o : ChatStore.history) o.photo = null;  // 历史仅保留最近一张图
        ChatStore.history.add(m);
        addUserViews(m);
        ChatStore.saveCurrentSession(this);   // 用户消息即落盘
        startReply();
    }

    // ---------------- 回复保活（v1.9.2） ----------------

    /** 回复进行中持有 PARTIAL_WAKE_LOCK：退到后台/熄屏后 CPU 不休眠，
     *  网络流继续，回答完成才释放（静态：退出发界面/重进不丢）。10 分钟超时兜底防泄漏。 */
    private static android.os.PowerManager.WakeLock replyLock = null;

    private static void acquireReplyLock(android.content.Context c) {
        try {
            if (replyLock == null) {
                android.os.PowerManager pm =
                        (android.os.PowerManager) c.getSystemService(android.content.Context.POWER_SERVICE);
                replyLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "WatchDS:reply");
                replyLock.setReferenceCounted(false);
            }
            if (!replyLock.isHeld()) replyLock.acquire(10 * 60 * 1000L);
        } catch (Throwable ignore) { }
    }

    private static void releaseReplyLock() {
        try {
            if (replyLock != null && replyLock.isHeld()) replyLock.release();
        } catch (Throwable ignore) { }
    }

    private void startReply() {
        ChatStore.busy = true;
        acquireReplyLock(this);   // v1.9.2：回答完成前不休眠
        busyText = new StringBuilder();
        busyBubble = addBubble("assistant", "…");
        final long[] lastPaint = {0L};
        Api.chat(this, ChatStore.history, new Api.CB() {
            @Override public void onDelta(String piece) {
                if (busyBubble == null) return;
                busyText.append(piece);
                // 节流：约 5 次/秒刷新，低端表上避免每个 token 全量重排版
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastPaint[0] >= 200) {
                    lastPaint[0] = now;
                    busyBubble.setText(busyText.toString());
                    scrollDown();
                }
            }
            @Override public void onStatus(String s) {
                // 阶段提示（安全验证/上传图片等），不进正文
                if (busyBubble != null && busyText.length() == 0) {
                    busyBubble.setText(s);
                    scrollDown();
                }
            }
            @Override public void onDone() {
                releaseReplyLock();   // v1.9.2：回答完成，允许休眠
                if (busyBubble == null) {
                    // 界面已重建（重进 app / 字体重建），只落盘历史并通知刷新
                    String full = busyText == null ? "" : busyText.toString().trim();
                    if (full.length() > 0) {
                        ChatStore.history.add(new ChatStore.Msg("assistant", full));
                        ChatStore.saveCurrentSession(ChatActivity.this);
                        ChatStore.sessionVersion++;
                    }
                    ChatStore.busy = false;
                    return;
                }
                String full = busyText.toString().trim();
                if (full.length() == 0) full = "（无回复内容）";
                busyBubble.setText(full);
                ChatStore.history.add(new ChatStore.Msg("assistant", full));
                ChatStore.saveCurrentSession(ChatActivity.this);   // 回复完成落盘
                ChatStore.sessionVersion++;   // v1.9.2：重进界面时 onResume 据此重建
                busyBubble = null;
                busyText = null;
                ChatStore.busy = false;
                scrollDown();
            }
            @Override public void onError(String msg) {
                releaseReplyLock();   // v1.9.2：出错也释放
                if (busyBubble != null) {
                    busyBubble.setTextColor(0xFFFF7A7A);
                    busyBubble.setText("出错了：" + msg);
                }
                busyBubble = null;
                busyText = null;
                ChatStore.busy = false;
                scrollDown();
            }
        });
        scrollDown();
    }

    // ---------------------------------------------------------------- 语音输入

    /** 麦克风按钮：未录音→开始；录音中→结束并识别 */
    private void toggleVoice() {
        if (voice != null && voice.isRunning()) {
            voice.stop();
            return;
        }
        if (ChatStore.getUserToken(this).length() == 0) {
            toast("语音输入需先登录账号");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            startVoice();
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM_MIC);
        }
    }

    private void startVoice() {
        if (!OpusEncoder.loadLib()) { toast("语音组件加载失败"); return; }
        savedInputText = input.getText().toString();
        input.setText("");
        input.setHint("聆听中…点麦克风结束");
        setMicRecording(true);
        voice = new VoiceInput(this, new VoiceInput.CB() {
            @Override public void onState(String s) {
                input.setHint(s);
            }
            @Override public void onResult(String text) {
                String merged = savedInputText + text;
                input.setText(merged);
                input.setSelection(merged.length());
                restoreAfterVoice();
            }
            @Override public void onError(String msg) {
                toast(msg);
                input.setText(savedInputText);
                input.setSelection(savedInputText.length());
                restoreAfterVoice();
            }
        });
        if (!voice.start()) {
            input.setText(savedInputText);
            restoreAfterVoice();
        }
    }

    private void restoreAfterVoice() {
        input.setHint("询问…");
        setMicRecording(false);
        voice = null;
    }

    /** 麦克风按钮状态：常态＝灰底平面麦标+「语音」；录音中＝红底停止标+「停止」 */
    private void setMicRecording(boolean recording) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(recording ? 0xFFE53935 : 0x33FFFFFF);
        g.setCornerRadius(dp(22));
        micBtn.setBackground(g);
        micBtn.setText(recording ? "停止" : "语音");
        micBtn.setCompoundDrawablesWithIntrinsicBounds(
                recording ? R.drawable.ic_stop : R.drawable.ic_mic, 0, 0, 0);
    }

    // ---------------------------------------------------------------- 相机

    private void openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startActivityForResult(new Intent(this, CameraActivity.class), REQ_CAMERA);
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERM_CAM);
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_PERM_CAM && res.length > 0
                && res[0] == PackageManager.PERMISSION_GRANTED) {
            startActivityForResult(new Intent(this, CameraActivity.class), REQ_CAMERA);
        } else if (req == REQ_PERM_SD && res.length > 0
                && res[0] == PackageManager.PERMISSION_GRANTED) {
            if (ChatStore.tryLoadFromSdcard(this)) toast("已从 watchai.conf 读取 Token");
        } else if (req == REQ_PERM_MIC && res.length > 0
                && res[0] == PackageManager.PERMISSION_GRANTED) {
            startVoice();
        } else if (req == REQ_PERM_MIC) {
            toast("需要麦克风权限才能语音输入");
        }
    }

    @Override protected void onDestroy() {
        if (voice != null) voice.cancel();
        super.onDestroy();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_CAMERA && res == RESULT_OK && ChatStore.pendingPhoto != null) {
            if (ChatStore.hasPhotoPrompts(this)) showPhotoPicker();
            else doSend();   // 未配置问法时保持旧行为：默认提示词直发
        }
    }

    // ---------------------------------------------------------------- 拍照后选问法

    /** 拍照返回后的提问选择层：缩略图 + 2x2 预设问法 + 自定义/取消。
     *  预设问法可在设置里改（ChatStore pp0..pp3）。 */
    private void showPhotoPicker() {
        final FrameLayout shade = new FrameLayout(this);
        shade.setBackgroundColor(0xF2000000);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText("拍好了，怎么问？");
        title.setTextColor(0xFF9AA0AA);
        sz(title, 11);
        title.setGravity(Gravity.CENTER);
        box.addView(title, new LinearLayout.LayoutParams(-1, -2));

        ImageView iv = new ImageView(this);
        Bitmap thumb = decodeThumb(ChatStore.pendingPhoto, 160);
        if (thumb != null) iv.setImageBitmap(thumb);
        iv.setBackgroundColor(0xFF101018);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(12));
            }
        });
        iv.setClipToOutline(true);
        LinearLayout.LayoutParams ivl = new LinearLayout.LayoutParams(dp(64), dp(64));
        ivl.topMargin = dp(5);
        box.addView(iv, ivl);

        LinearLayout row1 = new LinearLayout(this);
        LinearLayout row2 = new LinearLayout(this);
        for (LinearLayout r : new LinearLayout[]{row1, row2}) {
            r.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.topMargin = dp(7);
            box.addView(r, rlp);
        }
        for (int i = 0; i < ChatStore.PHOTO_PROMPT_COUNT; i++) {
            final String p = ChatStore.getPhotoPrompt(this, i);
            TextView b = (TextView) bigBtn(p.length() > 0 ? p : "—", 0xFF26314A, 0xFFE8EAF0, false);
            sz(b, 11);
            b.setSingleLine();
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    hidePhotoPicker();
                    input.setText(p);
                    doSend();
                }
            });
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(0, dp(40), 1f);
            bl.leftMargin = bl.rightMargin = dp(3);
            (i < 2 ? row1 : row2).addView(b, bl);
        }

        LinearLayout last = new LinearLayout(this);
        last.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-1, -2);
        llp.topMargin = dp(8);
        last.setLayoutParams(llp);

        TextView custom = (TextView) bigBtn("自定义…", 0x33FFFFFF, 0xFF9AA0AA, false);
        sz(custom, 11);
        custom.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                hidePhotoPicker();
                toast("照片已附，输入问题后点发送");
                input.requestFocus();
                ((android.view.inputmethod.InputMethodManager)
                        getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(input, 0);
            }
        });
        last.addView(custom, new LinearLayout.LayoutParams(0, dp(36), 1f));

        TextView cancel = (TextView) bigBtn("取消", 0x33FFFFFF, 0xFF9AA0AA, false);
        sz(cancel, 11);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                hidePhotoPicker();
                ChatStore.pendingPhoto = null;
                toast("已丢弃照片");
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        clp.leftMargin = dp(6);
        last.addView(cancel, clp);

        box.addView(last);

        shade.addView(box, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        rootLayer.addView(shade, new FrameLayout.LayoutParams(-1, -1));
        photoPicker = shade;
    }

    private void hidePhotoPicker() {
        if (photoPicker != null) {
            rootLayer.removeView(photoPicker);
            photoPicker = null;
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
