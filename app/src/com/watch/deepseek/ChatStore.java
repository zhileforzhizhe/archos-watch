package com.watch.deepseek;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

/** 全局状态与配置存取（仅官方账号模式）+ 本地多会话持久化。
 *  多会话为本地管理：每个会话保存消息文本与官方 wsid/wparent，
 *  切换即恢复（对齐 DeepSeek App 左侧会话栏的切换/新建/删除）。 */
public final class ChatStore {

    /** 默认的拍照识别提示词 */
    public static final String DEFAULT_VISION_PROMPT =
            "请识别这张图片：简要描述内容，如有文字请完整读出。";

    /** 拍照后可选的预设问法（设置页可改，拍完照选用其一） */
    public static final int PHOTO_PROMPT_COUNT = 4;
    public static final String[] DEFAULT_PHOTO_PROMPTS = {
            "请按照顺序给出选择题的答案，回答风格简洁，不要输出太多字",
            "以上的判断题请直接给出对错",
            "以上的多选题，请直接给出答案",
            "根据图中的题型自主给出答案，要求输出简洁，但并不是只要选项答案"
    };

    public static String getPhotoPrompt(Context c, int i) {
        String def = i >= 0 && i < DEFAULT_PHOTO_PROMPTS.length ? DEFAULT_PHOTO_PROMPTS[i] : "";
        return prefs(c).getString("pp" + i, def).trim();
    }

    public static void setPhotoPrompt(Context c, int i, String v) {
        prefs(c).edit().putString("pp" + i, v == null ? "" : v.trim()).apply();
    }

    /** 是否配置了至少一条问法（没有则拍照保持旧行为：默认提示词直发） */
    public static boolean hasPhotoPrompts(Context c) {
        for (int i = 0; i < PHOTO_PROMPT_COUNT; i++)
            if (getPhotoPrompt(c, i).length() > 0) return true;
        return false;
    }

    public static final String CONF_FILE = "watchai.conf";   // /sdcard/watchai.conf

    // ---------------- 屏幕方向锁定（v1.8.2） ----------------
    // 本机加速度计轴向与面板安装不一致：跟随传感器的界面会转错方向，
    // 故默认锁定 nosensor（自然正向）。设置里可切换。

    /** 方向是否锁定（默认 true） */
    public static boolean isOrientationLocked(Context c) {
        return prefs(c).getBoolean("orientLock", true);
    }

    public static void setOrientationLocked(Context c, boolean v) {
        prefs(c).edit().putBoolean("orientLock", v).apply();
    }

    /** v1.8.9：相机侧键快门连击数——1=单击拍（快） 2=双击拍（防误触）。
     *  用户要求不要默认单击，默认改为 2 */
    public static int getCamShutterClicks(Context c) {
        return prefs(c).getInt("cam_clicks", 2) == 1 ? 1 : 2;
    }

    public static void setCamShutterClicks(Context c, int v) {
        prefs(c).edit().putInt("cam_clicks", v == 2 ? 2 : 1).apply();
    }

    /** 在 Activity onCreate/onResume 里调用：按偏好应用方向 */
    public static void applyOrientationLock(android.app.Activity a) {
        a.setRequestedOrientation(isOrientationLocked(a)
                ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_NOSENSOR
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR);
    }

    // ---------------- 快捷按钮动作（三选一循环） ----------------
    public static final String QB_CAMERA   = "camera";
    public static final String QB_VOICE    = "voice";
    public static final String QB_SETTINGS = "settings";
    public static final String QB_NONE     = "none";   // v1.8.9：单击档默认"无"（保持电源键正常关屏）

    /** 一条消息 */
    public static final class Msg {
        public final String role;   // "user" | "assistant"
        public String text;
        public byte[] photo;        // 仅 user 消息可能携带（JPEG 字节，仅最近一条保留，不持久化）
        public Msg(String role, String text) { this.role = role; this.text = text; }
    }

    public static final List<Msg> history = new ArrayList<Msg>();
    public static byte[] pendingPhoto = null;   // CameraActivity -> ChatActivity 传图
    public static volatile boolean busy = false;

    /** 会话变更版本号：切换/新建/删除时 +1，聊天页据此在 onResume 重建消息视图 */
    public static volatile int sessionVersion = 0;

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("watchai_cfg", Context.MODE_PRIVATE);
    }

    // ---------------- 官方账号 ----------------

    public static String getUserToken(Context c) { return prefs(c).getString("utoken", "").trim(); }
    public static void saveUserToken(Context c, String t) {
        prefs(c).edit().putString("utoken", t == null ? "" : t.trim()).apply();
    }

    public static String getWebSessionId(Context c) { return prefs(c).getString("wsid", "").trim(); }
    public static long getWebParentId(Context c)    { return prefs(c).getLong("wparent", 0); }
    public static void saveWebSession(Context c, String sid, long parentId) {
        prefs(c).edit().putString("wsid", sid == null ? "" : sid.trim())
                .putLong("wparent", parentId).apply();
    }
    public static void clearWebSession(Context c) {
        prefs(c).edit().remove("wsid").remove("wparent").apply();
    }

    /** Token 为空时尝试从 /sdcard/watchai.conf 读取。
     *  支持的行：token=xxx（# 开头为注释）。
     *  返回 true 表示读到了 token。 */
    public static boolean tryLoadFromSdcard(Context c) {
        try {
            File f = new File(Environment.getExternalStorageDirectory(), CONF_FILE);
            if (!f.isFile()) return false;
            BufferedReader r = new BufferedReader(new FileReader(f));
            String token = null, line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                String k = eq > 0 ? line.substring(0, eq).trim().toLowerCase() : "";
                String v = eq > 0 ? line.substring(eq + 1).trim() : line;
                if (k.equals("token") || k.equals("user_token") || k.equals("usertoken")) token = v;
            }
            r.close();
            if (token == null || token.length() == 0) return false;
            prefs(c).edit().putString("utoken", token).apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------- 快捷按钮（侧键连击） ----------------

    /** 读取某档连击配置的动作（1 下默认"无"保持关屏，2 下默认拍照，4 下默认语音输入）；
     *  旧版本存的 app 等非法值回退到默认 */
    public static String getQuickAction(Context c, int clicks) {
        String def = clicks == 1 ? QB_NONE : (clicks == 2 ? QB_CAMERA : QB_VOICE);
        String v = prefs(c).getString("qb" + clicks, def);
        if (!QB_CAMERA.equals(v) && !QB_VOICE.equals(v)
                && !QB_SETTINGS.equals(v) && !QB_NONE.equals(v)) v = def;
        return v;
    }

    public static void setQuickAction(Context c, int clicks, String action) {
        prefs(c).edit().putString("qb" + clicks,
                action == null ? QB_NONE : action).apply();
    }
    /** 循环：无 → 拍照 → 语音输入 → 打开设置 → 无 */
    public static String nextQuickAction(String a) {
        if (QB_NONE.equals(a)) return QB_CAMERA;
        if (QB_CAMERA.equals(a)) return QB_VOICE;
        if (QB_VOICE.equals(a)) return QB_SETTINGS;
        return QB_NONE;
    }

    /** 动作中文名 */
    public static String quickActionLabel(String a) {
        if (QB_NONE.equals(a)) return "无";
        if (QB_VOICE.equals(a)) return "语音输入";
        if (QB_SETTINGS.equals(a)) return "打开设置";
        return "拍照";
    }

    // ---------------- 对话选项（v1.8.9） ----------------

    /** 深度思考（服务端推理链），默认关 */
    public static boolean isDeepThink(Context c) {
        return prefs(c).getBoolean("deepThink", false);
    }

    public static void setDeepThink(Context c, boolean v) {
        prefs(c).edit().putBoolean("deepThink", v).apply();
    }

    /** 智能搜索（联网），默认关 */
    public static boolean isWebSearch(Context c) {
        return prefs(c).getBoolean("webSearch", false);
    }

    public static void setWebSearch(Context c, boolean v) {
        prefs(c).edit().putBoolean("webSearch", v).apply();
    }

    /** 是否在回复里显示思维链（仅深度思考开时有效），默认关 */
    public static boolean isShowCoT(Context c) {
        return prefs(c).getBoolean("showCoT", false);
    }

    public static void setShowCoT(Context c, boolean v) {
        prefs(c).edit().putBoolean("showCoT", v).apply();
    }

    // ---------------- 界面字体缩放（v1.9.1） ----------------

    /** 字体缩放范围：0.8~1.4，步进 0.1 */
    public static final float FONT_SCALE_MIN = 0.8f, FONT_SCALE_MAX = 1.4f;

    /** 界面文字缩放（作用于全部 sp 文字，含聊天气泡），默认 1.0 */
    public static float getFontScale(Context c) {
        float v = prefs(c).getFloat("fontScale", 1.0f);
        if (v < FONT_SCALE_MIN) v = FONT_SCALE_MIN;
        if (v > FONT_SCALE_MAX) v = FONT_SCALE_MAX;
        return v;
    }

    /** 写入字体缩放（内部按 0.1 取整并夹到范围内），返回实际存入值 */
    public static float setFontScale(Context c, float v) {
        float s = Math.round(Math.max(FONT_SCALE_MIN, Math.min(FONT_SCALE_MAX, v)) * 10f) / 10f;
        prefs(c).edit().putFloat("fontScale", s).apply();
        return s;
    }

    /** v1.9.1：按字体缩放偏好包装 Context（Configuration.fontScale 缩放全部 sp 文字）。
     *  实测 Android 7.1 冷启动会被系统 override config 覆盖（recreate 才生效），
     *  弃用；改为 Activity 内 sz() 显式缩放。保留方法以兼容旧调用者。 */
    public static android.content.Context wrapFontScale(Context base) {
        return base;
    }

    // ---------------- 本地多会话 ----------------

    /** 会话列表条目 */
    public static final class SessMeta {
        public final String id, title;
        public SessMeta(String id, String title) { this.id = id; this.title = title; }
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("watchai_sessions", Context.MODE_PRIVATE);
    }

    /** 当前会话 id；无则就地新建一个（不动内存） */
    public static String getCurrentSessionId(Context c) {
        String cur = sp(c).getString("cur", "");
        if (cur.length() == 0) {
            cur = String.valueOf(System.currentTimeMillis());
            sp(c).edit().putString("cur", cur).apply();
        }
        return cur;
    }

    /** 启动时加载当前会话到内存（首次启动内存保持空） */
    public static void loadCurrentSession(Context c) {
        String cur = sp(c).getString("cur", "");
        if (cur.length() == 0) {
            getCurrentSessionId(c);   // 首次：仅登记 id
            return;
        }
        loadSessionIntoMemory(c, cur);
    }

    /** 新建空会话并切换（当前会话先落盘） */
    public static String newSession(Context c) {
        saveCurrentSession(c);
        String id = String.valueOf(System.currentTimeMillis());
        sp(c).edit().putString("cur", id).apply();
        for (Msg m : history) m.photo = null;   // 释放图片内存
        history.clear();
        pendingPhoto = null;
        clearWebSession(c);   // 新会话：下条消息由 DeepSeekWeb 重新 createSession
        sessionVersion++;
        return id;
    }

    /** 切换会话：当前落盘 → 加载目标 */
    public static void switchSession(Context c, String id) {
        if (id.equals(sp(c).getString("cur", ""))) return;
        saveCurrentSession(c);
        loadSessionIntoMemory(c, id);
        sessionVersion++;
    }

    /** 从存储加载某会话进内存（history + 官方 wsid/wparent 一并恢复） */
    private static void loadSessionIntoMemory(Context c, String id) {
        history.clear();
        pendingPhoto = null;
        String wsid = "";
        long wp = 0;
        try {
            JSONObject o = new JSONObject(sp(c).getString("s_" + id, "{}"));
            wsid = o.optString("ws", "");
            wp = o.optLong("wp", 0);
            JSONArray m = o.optJSONArray("m");
            if (m != null) {
                for (int i = 0; i < m.length(); i++) {
                    JSONObject e = m.getJSONObject(i);
                    history.add(new Msg(e.optString("r", "user"), e.optString("x", "")));
                }
            }
        } catch (Exception ignore) { }
        // 官方会话 id 同步回主 prefs，DeepSeekWeb 无需感知多会话
        prefs(c).edit().putString("wsid", wsid).putLong("wparent", wp).apply();
        sp(c).edit().putString("cur", id).apply();
    }

    /** 把内存中的会话持久化到当前会话（消息文本 + wsid/wparent）。
     *  标题取第一条用户消息前 12 字，只在首次（标题为空）时生成。 */
    public static void saveCurrentSession(Context c) {
        String cur = sp(c).getString("cur", "");
        if (cur.length() == 0) return;
        String title = "";
        int cl = 0;
        try {
            JSONObject old = new JSONObject(sp(c).getString("s_" + cur, "{}"));
            title = old.optString("t", "");
            cl = old.optInt("cl", 0);
        } catch (Exception ignore) { }
        if (title.length() == 0) {
            for (Msg m : history) {
                if ("user".equals(m.role) && m.text != null && m.text.length() > 0) {
                    String t = m.text.replace('\n', ' ').trim();
                    title = t.length() > 12 ? t.substring(0, 12) : t;
                    break;
                }
            }
        }
        try {
            JSONObject o = new JSONObject();
            o.put("t", title);
            o.put("ws", getWebSessionId(c));
            o.put("wp", getWebParentId(c));
            JSONArray arr = new JSONArray();
            for (Msg m : history) {
                arr.put(new JSONObject()
                        .put("r", m.role)
                        .put("x", m.text == null ? "" : m.text));
            }
            o.put("m", arr);
            o.put("cl", cl);   // 云端来源标记跨保存保留
            sp(c).edit().putString("s_" + cur, o.toString()).apply();
        } catch (Exception ignore) { }
        // 维护会话 id 列表（新在前）
        String list = sp(c).getString("slist", "");
        if (!("," + list + ",").contains("," + cur + ",")) {
            list = list.length() == 0 ? cur : cur + "," + list;
            sp(c).edit().putString("slist", list).apply();
        }
    }

    /** 会话列表（新在前；顺带确保当前会话已落盘入列） */
    public static List<SessMeta> listSessions(Context c) {
        getCurrentSessionId(c);
        saveCurrentSession(c);
        List<SessMeta> out = new ArrayList<SessMeta>();
        for (String id : sp(c).getString("slist", "").split(",")) {
            id = id.trim();
            if (id.length() == 0) continue;
            String title = "";
            try {
                title = new JSONObject(sp(c).getString("s_" + id, "{}")).optString("t", "");
            } catch (Exception ignore) { }
            out.add(new SessMeta(id, title.length() > 0 ? title : "会话"));
        }
        return out;
    }

    // ---------------- 云端会话同步（v1.8） ----------------

    /** 按云端会话 id（ws）找本地会话 id；找不到返回 "" */
    public static String findIdByWs(Context c, String ws) {
        if (ws == null || ws.length() == 0) return "";
        for (String id : sp(c).getString("slist", "").split(",")) {
            id = id.trim();
            if (id.length() == 0) continue;
            try {
                if (ws.equals(new JSONObject(sp(c).getString("s_" + id, "{}")).optString("ws", "")))
                    return id;
            } catch (Exception ignore) { }
        }
        return "";
    }

    /** 导入云端会话：已有同 ws 的本地会话则复用并刷新标题，否则新建本地条目（空历史）。
     *  返回本地会话 id。 */
    public static String importCloudSession(Context c, String ws, String title) {
        String exist = findIdByWs(c, ws);
        if (exist.length() > 0) {
            try {
                JSONObject o = new JSONObject(sp(c).getString("s_" + exist, "{}"));
                if (title != null && title.length() > 0) o.put("t", title);
                o.put("cl", 1);   // 云端来源标记：切换时总是重新拉取
                sp(c).edit().putString("s_" + exist, o.toString()).apply();
            } catch (Exception ignore) { }
            return exist;
        }
        String id = String.valueOf(System.currentTimeMillis());
        try {
            JSONObject o = new JSONObject();
            o.put("t", title == null ? "会话" : title);
            o.put("ws", ws);
            o.put("wp", 0);
            o.put("m", new JSONArray());
            o.put("cl", 1);
            sp(c).edit().putString("s_" + id, o.toString()).apply();
        } catch (Exception ignore) { }
        String list = sp(c).getString("slist", "");
        list = list.length() == 0 ? id : id + "," + list;
        sp(c).edit().putString("slist", list).apply();
        return id;
    }

    /** 某会话是否云端来源（cl 标记） */
    public static boolean isCloudSourced(Context c, String id) {
        try {
            return new JSONObject(sp(c).getString("s_" + id, "{}")).optInt("cl", 0) == 1;
        } catch (Exception e) { return false; }
    }

    /** 某会话的云端会话 id（ws），无返回 "" */
    public static String getSessionWs(Context c, String id) {
        try {
            return new JSONObject(sp(c).getString("s_" + id, "{}")).optString("ws", "");
        } catch (Exception e) { return ""; }
    }

    /** 用云端拉取的消息填充某本地会话（历史清空重填 + 续聊父节点更新），并落盘 */
    public static void fillFromCloud(Context c, String id, List<Msg> msgs, long wparent) {
        String cur = sp(c).getString("cur", "");
        if (id.equals(cur)) {
            history.clear();
            pendingPhoto = null;
            for (Msg m : msgs) history.add(m);
            saveCurrentSession(c);
        } else {
            try {
                JSONObject o = new JSONObject(sp(c).getString("s_" + id, "{}"));
                JSONArray arr = new JSONArray();
                for (Msg m : msgs) {
                    arr.put(new JSONObject().put("r", m.role).put("x", m.text == null ? "" : m.text));
                }
                o.put("m", arr);
                if (wparent > 0) o.put("wp", wparent);
                sp(c).edit().putString("s_" + id, o.toString()).apply();
            } catch (Exception ignore) { }
        }
    }

    /** 删除会话；若删的是当前会话，切到最新剩余（没有则就地新空会话） */
    public static void deleteSession(Context c, String id) {
        String cur = sp(c).getString("cur", "");
        sp(c).edit().remove("s_" + id).apply();
        StringBuilder nb = new StringBuilder();
        for (String s : sp(c).getString("slist", "").split(",")) {
            s = s.trim();
            if (s.length() > 0 && !s.equals(id)) {
                if (nb.length() > 0) nb.append(',');
                nb.append(s);
            }
        }
        sp(c).edit().putString("slist", nb.toString()).apply();
        if (id.equals(cur)) {
            String first = nb.length() == 0 ? ""
                    : (nb.indexOf(",") >= 0 ? nb.substring(0, nb.indexOf(",")) : nb.toString());
            if (first.length() > 0) {
                loadSessionIntoMemory(c, first.trim());
            } else {
                String nid = String.valueOf(System.currentTimeMillis());
                sp(c).edit().putString("cur", nid).apply();
                history.clear();
                pendingPhoto = null;
                clearWebSession(c);
            }
        }
        sessionVersion++;
    }
}
