package com.watch.deepseek;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.List;

/** chat.deepseek.com 私有协议客户端（社区逆向 = 手机版 DeepSeek 同款后端）。
 *  鉴权：userToken；PoW：DeepSeekHashV1；流式：私有 SSE patch 协议。
 *  协议细节 2026-11 实测校准（详见 README「移植版协议」一节）。 */
public final class DeepSeekWeb {

    private static final String BASE = "https://chat.deepseek.com";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private DeepSeekWeb() { }

    // ================================================================ 主入口

    /** 发送一轮对话（与 Api.chat 同构）。history 仅取最后一条 user 消息作为 prompt；
     *  多轮上下文由服务端会话（parent 链）维护。 */
    public static void chat(final Context ctx, final List<ChatStore.Msg> history, final Api.CB cb) {
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                try {
                    final String token = ChatStore.getUserToken(ctx);
                    if (token.length() == 0) { fail(h, cb, "官方模式未登录，请到设置中粘贴 userToken"); return; }

                    // ---- 取最后一条 user 消息 ----
                    String prompt = "";
                    byte[] photo = null;
                    for (int i = history.size() - 1; i >= 0; i--) {
                        ChatStore.Msg m = history.get(i);
                        if ("user".equals(m.role)) {
                            prompt = m.text == null ? "" : m.text;
                            photo = m.photo;
                            break;
                        }
                    }
                    if (prompt.length() == 0 && photo == null) { fail(h, cb, "没有可发送的内容"); return; }

                    // ---- 上传图片（如有） ----
                    JSONArray refFiles = new JSONArray();
                    if (photo != null && photo.length > 0) {
                        status(h, cb, "正在上传图片…");
                        String fid = uploadFile(ctx, token, photo);
                        if (fid == null) { fail(h, cb, "图片上传失败"); return; }
                        // 上传后文件是 PENDING（服务端解析+审核中），必须轮询到
                        // SUCCESS 才能被 completion 引用，否则报 invalid ref file id
                        status(h, cb, "正在解析图片…");
                        waitForFileReady(token, fid, 150000);
                        refFiles.put(fid);
                    }

                    // ---- 会话 ----
                    String sid = ChatStore.getWebSessionId(ctx);
                    long parentId = ChatStore.getWebParentId(ctx);
                    if (sid.length() == 0) {
                        status(h, cb, "正在创建会话…");
                        sid = createSession(token);
                        if (sid == null) { fail(h, cb, "创建会话失败"); return; }
                        ChatStore.saveWebSession(ctx, sid, 0);
                        parentId = 0;
                    }

                    // ---- 首条消息附上手表场景说明（服务端无 system prompt） ----
                    if (parentId == 0) {
                        prompt = "（我在小屏智能手表上使用你，请用简洁中文回答，默认不超过80字。）\n\n" + prompt;
                    }

                    // ---- PoW ----
                    status(h, cb, "正在通过安全验证…");
                    String powHeader = makePow(token, "/api/v0/chat/completion");
                    if (powHeader == null) { fail(h, cb, "安全验证挑战获取失败"); return; }

                    // ---- completion ----
                    JSONObject body = new JSONObject();
                    body.put("chat_session_id", sid);
                    body.put("parent_message_id", parentId > 0 ? (Object) Long.valueOf(parentId) : JSONObject.NULL);
                    body.put("prompt", prompt);
                    body.put("thinking_enabled", ChatStore.isDeepThink(ctx));   // v1.8.9：设置页可切换
                    body.put("search_enabled", ChatStore.isWebSearch(ctx));
                    body.put("action", JSONObject.NULL);
                    body.put("preempt", false);
                    if (refFiles.length() > 0) body.put("ref_file_ids", refFiles);
                    else body.put("ref_file_ids", new JSONArray());   // 422 实测：无图也必须带空数组

                    conn = (HttpURLConnection) new URL(BASE + "/api/v0/chat/completion").openConnection();
                    conn.setRequestMethod("POST");
                    applyHeaders(conn, token);
                    conn.setRequestProperty("Accept", "text/event-stream");
                    conn.setRequestProperty("x-ds-pow-response", powHeader);
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(300000);
                    conn.setDoOutput(true);
                    byte[] payload = body.toString().getBytes("UTF-8");
                    OutputStream os = conn.getOutputStream();
                    os.write(payload);
                    os.flush();
                    os.close();

                    int code = conn.getResponseCode();
                    if (code != 200) {
                        String err = readAll(conn.getErrorStream());
                        fail(h, cb, "HTTP " + code + (err.length() > 0 ? "：" + extractErr(err) : ""));
                        return;
                    }

                    // ---- SSE 解析 ----
                    final SseState st = new SseState();
                    st.showCoT = ChatStore.isShowCoT(ctx);   // v1.8.9：是否显示思维链
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), "UTF-8"));
                    String line;
                    boolean sawSse = false;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith("event:")) {
                            st.event = line.substring(6).trim();
                            sawSse = true;
                            continue;
                        }
                        if (line.startsWith("data:")) {
                            sawSse = true;
                            String payloadLine = line.substring(5).trim();
                            if (payloadLine.length() == 0) continue;
                            JSONObject jo;
                            try { jo = new JSONObject(payloadLine); } catch (Exception e) { continue; }
                            handleData(h, cb, st, jo);
                            if (st.closed) break;
                            continue;
                        }
                        if (line.length() == 0) { st.event = null; continue; }
                        // HTTP 200 但返回普通 JSON 错误（非 SSE），如 invalid ref file id：
                        // {"code":0,"data":{"biz_code":9,"biz_msg":"invalid ref file id"}}
                        if (!sawSse && line.trim().startsWith("{")) {
                            try {
                                JSONObject jo = new JSONObject(line.trim());
                                JSONObject d = jo.optJSONObject("data");
                                if (d != null && d.optInt("biz_code", 0) != 0) {
                                    fail(h, cb, d.optString("biz_msg", "服务端错误 biz_code "
                                            + d.optInt("biz_code")));
                                    return;
                                }
                                if (jo.optInt("code", -1) != 0) {
                                    fail(h, cb, jo.optString("msg", "服务端错误 code "
                                            + jo.optInt("code")));
                                    return;
                                }
                            } catch (Exception ignore) { }
                        }
                    }
                    r.close();

                    if (st.content.length() == 0 && st.errMsg != null) {
                        fail(h, cb, st.errMsg);
                        return;
                    }
                    if (st.respMsgId > 0) {
                        ChatStore.saveWebSession(ctx, sid, st.respMsgId);
                    }
                    h.post(new Runnable() { @Override public void run() { cb.onDone(); } });

                } catch (Exception e) {
                    String m = e.getMessage();
                    fail(h, cb, m == null ? e.getClass().getSimpleName() : m);
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }, "ds-web-chat").start();
    }

    // ================================================================ SSE 状态

    private static final class SseState {
        String event;
        final StringBuilder content = new StringBuilder();
        long respMsgId = -1;
        boolean finished;
        boolean closed;
        String errMsg;
        // v1.8.9：思维链显示开关 + 已发思维链标记（用于「思考」前缀与分隔线）
        boolean showCoT;
        boolean cotStarted;
        boolean cotEnded;
        /** 当前 fragment（流式 patch 的目标，即最后一个 fragment）是否思维链 */
        boolean curFragIsThink;
    }

    /** 解析一条 SSE data 载荷（私有 patch 协议，格式以 2026-11-09 实抓流为准） */
    private static void handleData(Handler h, Api.CB cb, SseState st, JSONObject jo) {
        // ready 事件：{"request_message_id":1,"response_message_id":2,"model_type":"default"}
        if ("ready".equals(st.event)) {
            st.respMsgId = jo.optLong("response_message_id", -1);
            return;
        }
        if ("finish".equals(st.event) || "close".equals(st.event)) {
            if ("close".equals(st.event)) st.closed = true;
            return;
        }
        // 纯元数据事件：update_session（updated_at）/ title（会话标题，正文形 payload 但不是回复）
        if ("update_session".equals(st.event) || "title".equals(st.event)) return;

        String p = jo.optString("p", "");
        Object v = jo.opt("v");

        // v1.8.9：fragments 数组替换 patch（实测 2026-11-11 抓包）：
        // {"p":"response/fragments","v":[{THINK 完整版},{RESPONSE 正文开头}]}
        // 思维链结束、正文开始时出现；THINK 完整版与此前流式碎片重复须跳过，
        // RESPONSE 开头正常 emit，并更新"当前 fragment"类型供后续判向
        if (v instanceof JSONArray && p.equals("response/fragments")) {
            JSONArray fArr = (JSONArray) v;
            for (int i = 0; i < fArr.length(); i++) {
                JSONObject f = fArr.optJSONObject(i);
                if (f == null) continue;
                String ftype = f.optString("type", "");
                String fc = f.optString("content", "");
                if (fc.length() == 0) continue;
                if (ftype.toUpperCase().contains("THINK")) continue;   // 防 repeat
                if ("RESPONSE".equals(ftype) || ftype.length() == 0) {
                    emitBody(h, cb, st, fc);
                }
            }
            JSONObject lastF = fArr.optJSONObject(fArr.length() - 1);
            if (lastF != null) {
                st.curFragIsThink = lastF.optString("type", "")
                        .toUpperCase().contains("THINK");
            }
            return;
        }

        // v 为数组：BATCH patch 集合（逐条递归，元数据条目会被各自路径规则过滤）
        if (v instanceof JSONArray) {
            JSONArray arr = (JSONArray) v;
            for (int i = 0; i < arr.length(); i++) {
                Object e = arr.opt(i);
                if (e instanceof JSONObject) handleData(h, cb, st, (JSONObject) e);
            }
            return;
        }

        if (v instanceof JSONObject) {
            JSONObject vo = (JSONObject) v;
            // 首个 envelope：{"v":{"response":{message_id,status,WIP,"fragments":[{"type":"RESPONSE","content":"你好"}]}}}
            JSONObject resp = vo.optJSONObject("response");
            if (resp != null) {
                long mid = resp.optLong("message_id", -1);
                if (mid > 0) st.respMsgId = mid;
                String stat = resp.optString("status", "");
                if ("FINISHED".equals(stat)) st.finished = true;
                else if (stat.length() > 0 && !"WIP".equals(stat) && !"INCOMPLETE".equals(stat)
                        && !"QUASI_FINISHED".equals(stat)) st.errMsg = stat;
                JSONArray frags = resp.optJSONArray("fragments");
                if (frags != null) {
                    for (int i = 0; i < frags.length(); i++) {
                        JSONObject f = frags.optJSONObject(i);
                        if (f == null) continue;
                        String ftype = f.optString("type", "");
                        String fc = f.optString("content", "");
                        if (fc.length() == 0) continue;
                        // v1.8.9：思维链片段（type 含 THINK，实测 2026-11-11 抓包）
                        boolean isThink = ftype.toUpperCase().contains("THINK");
                        if ("RESPONSE".equals(ftype) || ftype.length() == 0) {
                            emitBody(h, cb, st, fc);
                        } else if (isThink) {
                            emitCoT(h, cb, st, fc);
                        }
                    }
                    // 记录"当前 fragment"（最后一个）是否思维链：后续 -1/content 与 p="" 按此判向
                    JSONObject lastF = frags.optJSONObject(frags.length() - 1);
                    if (lastF != null) {
                        st.curFragIsThink = lastF.optString("type", "")
                                .toUpperCase().contains("THINK");
                    }
                }
                return;
            }
            // 旧形态防御：对象本身就是 envelope
            long mid = vo.optLong("message_id", -1);
            if (mid > 0) st.respMsgId = mid;
            String stat = vo.optString("status", "");
            if (stat.length() > 0 && !stat.equals("WIP")) {
                if (stat.equals("FINISHED")) st.finished = true;
                else if (!stat.equals("INCOMPLETE")) st.errMsg = stat;
            }
            if (p.isEmpty()) {
                String t = vo.optString("text", "");
                if (t.length() == 0) t = vo.optString("content", "");
                if (t.length() > 0) emit(h, cb, st, t);
            }
            return;
        }

        if (v instanceof String) {
            String s = (String) v;
            // 状态路径
            if (p.equals("response/status") || p.equals("status")) {
                if (s.equals("FINISHED")) st.finished = true;
                else if (!s.equals("WIP") && !s.equals("INCOMPLETE")
                        && !s.equals("QUASI_FINISHED") && !s.equals("FINISHED")) st.errMsg = s;
                return;
            }
            // 正文白名单：无路径、content、response/content、response/fragments/-N/content。
            // v1.8.9：按"当前 fragment 是否思维链"状态机判向（fragments/-1 与 p="" 均
            // 指最后一个 fragment；实测两条路径思维链/正文混用，无法凭路径区分）
            if (p.isEmpty() || p.equals("content") || p.endsWith("/content")) {
                if (s.length() > 0) {
                    if (st.curFragIsThink) emitCoT(h, cb, st, s);
                    else emitBody(h, cb, st, s);
                }
                return;
            }
            // 其余一律元数据（quasi_status / accumulated_token_usage / search / thinking 等），忽略
            return;
        }
        // 其余（数字等元数据）忽略
    }

    private static void emit(Handler h, Api.CB cb, SseState st, String piece) {
        st.content.append(piece);
        h.post(new Runnable() { @Override public void run() { cb.onDelta(piece); } });
    }

    /** v1.8.9：正文片段——思维链之后首条正文补一条分隔线 */
    private static void emitBody(Handler h, Api.CB cb, SseState st, String piece) {
        if (st.cotStarted && !st.cotEnded) {
            st.cotEnded = true;
            String sep = "\n\n————\n";
            st.content.append(sep);
            h.post(new Runnable() { @Override public void run() { cb.onDelta(sep); } });
        }
        emit(h, cb, st, piece);
    }

    /** v1.8.9：思维链片段——关闭时不显示；开启时「思考」标记（首条）后逐段流出 */
    private static void emitCoT(Handler h, Api.CB cb, SseState st, String piece) {
        if (!st.showCoT) return;
        final String out;
        if (!st.cotStarted) {
            st.cotStarted = true;
            out = "〔思考〕" + piece;
        } else {
            out = piece;
        }
        st.content.append(out);
        h.post(new Runnable() { @Override public void run() { cb.onDelta(out); } });
    }

    // ================================================================ 协议辅助

    /** 统一请求头 */
    private static void applyHeaders(HttpURLConnection c, String token) {
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Origin", BASE);
        c.setRequestProperty("Referer", BASE + "/");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        if (token != null && token.length() > 0) {
            c.setRequestProperty("Authorization", "Bearer " + token);
        }
        c.setRequestProperty("x-app-version", "2.0.3");
        c.setRequestProperty("x-client-version", "2.0.3");
        c.setRequestProperty("x-client-platform", "web");
        c.setRequestProperty("x-client-locale", "zh_CN");
        c.setRequestProperty("x-client-timezone-offset", "480");
    }

    /** 新建会话，返回会话 id */
    private static String createSession(String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/api/v0/chat_session/create")
                .openConnection();
        c.setRequestMethod("POST");
        applyHeaders(c, token);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write("{}".getBytes("UTF-8"));
        os.flush();
        os.close();
        int code = c.getResponseCode();
        String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        if (code != 200) {
            throw new Exception("会话创建 HTTP " + code
                    + (resp.length() > 0 ? "：" + extractErr(resp) : ""));
        }
        JSONObject jo = new JSONObject(resp);
        if (jo.optInt("code", -1) != 0) {
            throw new Exception("会话创建 code " + jo.optInt("code") + "：" + jo.optString("msg"));
        }
        // 实测结构：data.biz_data.chat_session.id（id 嵌在 chat_session 对象里）
        JSONObject biz = jo.optJSONObject("data");
        if (biz != null) biz = biz.optJSONObject("biz_data");
        String id = null;
        if (biz != null) {
            JSONObject cs = biz.optJSONObject("chat_session");
            if (cs != null) id = cs.optString("id", null);
            if (id == null || id.length() == 0) id = biz.optString("id", null);
        }
        if (id == null || id.length() == 0) {
            throw new Exception("会话创建响应异常："
                    + resp.substring(0, Math.min(120, resp.length())));
        }
        return id;
    }

    /** 获取 PoW 挑战并求解，返回 x-ds-pow-response 头的值 */
    private static String makePow(String token, String targetPath) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/api/v0/chat/create_pow_challenge")
                .openConnection();
        c.setRequestMethod("POST");
        applyHeaders(c, token);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(new JSONObject().put("target_path", targetPath).toString().getBytes("UTF-8"));
        os.flush();
        os.close();
        String resp = readAll(c.getInputStream());
        JSONObject jo = new JSONObject(resp);
        if (jo.optInt("code", -1) != 0) return null;
        JSONObject biz = jo.optJSONObject("data");
        JSONObject ch = biz == null ? null : biz.optJSONObject("biz_data");
        // 实测结构：data.biz_data.challenge.{algorithm,...}（挑战对象嵌在 challenge 键下）
        if (ch != null) {
            JSONObject nested = ch.optJSONObject("challenge");
            if (nested != null) ch = nested;
        }
        if (ch == null) return null;

        String algorithm = ch.optString("algorithm", "DeepSeekHashV1");
        String challenge = ch.optString("challenge", "");
        String salt = ch.optString("salt", "");
        long expireAt = ch.optLong("expire_at", 0);
        long difficulty = ch.optLong("difficulty", 144000);
        String signature = ch.optString("signature", "");
        String tp = ch.optString("target_path", targetPath);
        if (challenge.length() == 0) return null;

        long answer;
        if ("DeepSeekHashV1".equals(algorithm)) {
            answer = Pow.solve(challenge, salt, expireAt, difficulty);
            if (answer < 0) return null;
        } else {
            return null;   // 未知算法
        }

        JSONObject out = new JSONObject();
        out.put("algorithm", algorithm);
        out.put("challenge", challenge);
        out.put("salt", salt);
        out.put("answer", answer);
        out.put("signature", signature);
        out.put("target_path", tp);
        return Base64.encodeToString(out.toString().getBytes("UTF-8"), Base64.NO_WRAP);
    }

    /** 上传图片文件，返回 file_id（上传同样需要 PoW） */
    private static String uploadFile(Context ctx, String token, byte[] jpeg) throws Exception {
        String powHeader = makePow(token, "/api/v0/file/upload_file");
        if (powHeader == null) return null;

        String boundary = "----WatchDS" + Long.toHexString(System.currentTimeMillis());
        ByteArrayOutputStreamRest bo = new ByteArrayOutputStreamRest();
        bo.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"image.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n").getBytes("UTF-8"));
        bo.write(jpeg);
        bo.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));

        HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/api/v0/file/upload_file")
                .openConnection();
        c.setRequestMethod("POST");
        applyHeaders(c, token);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setRequestProperty("x-ds-pow-response", powHeader);
        c.setConnectTimeout(20000);
        c.setReadTimeout(120000);
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(bo.toByteArray());
        os.flush();
        os.close();

        int code = c.getResponseCode();
        String resp = code == 200 ? readAll(c.getInputStream()) : readAll(c.getErrorStream());
        if (code != 200) {
            throw new Exception("图片上传 HTTP " + code
                    + (resp.length() > 0 ? "：" + extractErr(resp) : ""));
        }
        JSONObject jo = new JSONObject(resp);
        if (jo.optInt("code", -1) != 0) {
            throw new Exception("图片上传 code " + jo.optInt("code") + "：" + jo.optString("msg"));
        }
        JSONObject biz = jo.optJSONObject("data");
        if (biz != null) biz = biz.optJSONObject("biz_data");
        String id = "";
        if (biz != null) {
            id = biz.optString("id", "");
            if (id.length() == 0) id = biz.optString("file_id", "");
            // 防御：id 也可能嵌在 file 对象里
            if (id.length() == 0) {
                JSONObject f = biz.optJSONObject("file");
                if (f != null) {
                    id = f.optString("id", "");
                    if (id.length() == 0) id = f.optString("file_id", "");
                }
            }
        }
        if (id.length() == 0) {
            throw new Exception("图片上传响应异常："
                    + resp.substring(0, Math.min(120, resp.length())));
        }
        return id;
    }

    /** 轮询文件解析状态：上传后文件是 PENDING（服务端解析+审核中），
     *  轮询 GET /api/v0/file/fetch_files?file_ids=... 直到 SUCCESS；
     *  解析失败/超时抛异常。网页版同款流程。 */
    private static void waitForFileReady(String token, String fid, long timeoutMs) throws Exception {
        // v1.9.0 提速：轮询 2.5s→1s 且首次 500ms 即查（服务端图片解析通常 1-3s，
        // 旧间隔平均多等 1-2 秒）
        final long pollInterval = 1000;
        long deadline = System.currentTimeMillis() + timeoutMs;
        long nextSleep = 500;
        // 失败终态（前端 FileParseStatus 同款）
        final String[] failStates = {"FAILED", "CONTENT_FILTER", "CONTENT_TOO_LONG",
                "CANCELLED", "CONTENT_EMPTY", "_CUSTOM_SYSTEM_ERROR_FAIL"};
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(nextSleep);
            nextSleep = pollInterval;
            HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/api/v0/file/fetch_files?file_ids="
                    + URLEncoder.encode(fid, "UTF-8")).openConnection();
            c.setRequestMethod("GET");
            applyHeaders(c, token);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            int code = c.getResponseCode();
            String resp = code == 200 ? readAll(c.getInputStream()) : readAll(c.getErrorStream());
            if (code != 200) {
                throw new Exception("图片状态查询 HTTP " + code
                        + (resp.length() > 0 ? "：" + extractErr(resp) : ""));
            }
            JSONObject jo = new JSONObject(resp);
            if (jo.optInt("code", -1) != 0) {
                throw new Exception("图片状态查询 code " + jo.optInt("code") + "：" + jo.optString("msg"));
            }
            JSONObject biz = jo.optJSONObject("data");
            JSONObject bd = biz == null ? null : biz.optJSONObject("biz_data");
            JSONArray files = bd == null ? null : bd.optJSONArray("files");
            if (files != null) {
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f == null || !fid.equals(f.optString("id", ""))) continue;
                    String st = f.optString("status", "");
                    if ("SUCCESS".equals(st)) return;
                    for (String bad : failStates) {
                        if (bad.equals(st)) {
                            throw new Exception("图片解析失败（" + st + "）"
                                    + (f.optString("error_code", "").length() > 0
                                    ? " err=" + f.optString("error_code") : ""));
                        }
                    }
                    break;   // PENDING/PARSING → 继续轮询
                }
            }
            // 文件列表里没找到或仍在解析 → 继续
        }
        throw new Exception("图片解析超时，请重试");
    }

    /** 校验 token 是否有效（设置页用），true=有效 */    public static void verifyToken(final Context ctx, final String token, final VerifyCB cb) {
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(BASE + "/api/v0/users/settings")
                            .openConnection();
                    c.setRequestMethod("GET");
                    applyHeaders(c, token);
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    String resp = readAll(c.getInputStream());
                    final JSONObject jo = new JSONObject(resp);
                    final boolean ok = jo.optInt("code", -1) == 0;
                    h.post(new Runnable() { @Override public void run() { cb.onResult(ok, ""); } });
                } catch (final Exception e) {
                    h.post(new Runnable() { @Override public void run() { cb.onResult(false, e.getMessage()); } });
                }
            }
        }, "ds-verify").start();
    }

    public interface VerifyCB { void onResult(boolean ok, String err); }

    // ================================================================ 云端会话同步（v1.8）

    /** 拉取云端会话列表（fetch_page，实测 2026-11：data.biz_data.chat_sessions[]） */
    public static void fetchCloudSessions(final Context ctx, final SessionsCB cb) {
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final String token = ChatStore.getUserToken(ctx);
                    if (token.length() == 0) {
                        h.post(new Runnable() { @Override public void run() { cb.onResult(false, "未登录", null); } });
                        return;
                    }
                    HttpURLConnection c = (HttpURLConnection) new URL(
                            BASE + "/api/v0/chat_session/fetch_page?lte_cursor.pinned=false")
                            .openConnection();
                    c.setRequestMethod("GET");
                    applyHeaders(c, token);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(30000);
                    int code = c.getResponseCode();
                    String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
                    if (code != 200) throw new Exception("HTTP " + code);
                    JSONObject jo = new JSONObject(resp);
                    if (jo.optInt("code", -1) != 0) throw new Exception("code " + jo.optInt("code"));
                    JSONObject biz = jo.optJSONObject("data");
                    JSONArray arr = null;
                    if (biz != null) biz = biz.optJSONObject("biz_data");
                    if (biz != null) arr = biz.optJSONArray("chat_sessions");
                    final JSONArray out = arr != null ? arr : new JSONArray();
                    h.post(new Runnable() { @Override public void run() { cb.onResult(true, "", out); } });
                } catch (final Exception e) {
                    h.post(new Runnable() { @Override public void run() { cb.onResult(false, e.getMessage(), null); } });
                }
            }
        }, "ds-cloud-list").start();
    }

    public interface SessionsCB { void onResult(boolean ok, String err, org.json.JSONArray sessions); }

    /** 拉取某云端会话的消息历史（history_messages：chat_session.current_message_id 续聊父节点） */
    public static void fetchCloudMessages(final Context ctx, final String cloudSid, final MessagesCB cb) {
        final Handler h = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final String token = ChatStore.getUserToken(ctx);
                    HttpURLConnection c = (HttpURLConnection) new URL(
                            BASE + "/api/v0/chat/history_messages?chat_session_id="
                                    + URLEncoder.encode(cloudSid, "UTF-8"))
                            .openConnection();
                    c.setRequestMethod("GET");
                    applyHeaders(c, token);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(30000);
                    int code = c.getResponseCode();
                    String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
                    if (code != 200) throw new Exception("HTTP " + code);
                    JSONObject jo = new JSONObject(resp);
                    if (jo.optInt("code", -1) != 0) throw new Exception("code " + jo.optInt("code"));
                    JSONObject biz = jo.optJSONObject("data");
                    if (biz != null) biz = biz.optJSONObject("biz_data");
                    if (biz == null) throw new Exception("响应异常");
                    final JSONObject data = biz;
                    h.post(new Runnable() { @Override public void run() { cb.onResult(true, "", data); } });
                } catch (final Exception e) {
                    h.post(new Runnable() { @Override public void run() { cb.onResult(false, e.getMessage(), null); } });
                }
            }
        }, "ds-cloud-msgs").start();
    }

    public interface MessagesCB { void onResult(boolean ok, String err, org.json.JSONObject bizData); }

    /** 删除云端会话（fire-and-forget，失败静默——本地已删，云端残留可再同步） */
    public static void deleteCloudSession(final Context ctx, final String cloudSid) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String token = ChatStore.getUserToken(ctx);
                    HttpURLConnection c = (HttpURLConnection) new URL(
                            BASE + "/api/v0/chat_session/delete").openConnection();
                    c.setRequestMethod("POST");
                    applyHeaders(c, token);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(30000);
                    c.setDoOutput(true);
                    OutputStream os = c.getOutputStream();
                    os.write(new org.json.JSONObject()
                            .put("chat_session_ids", new org.json.JSONArray().put(cloudSid))
                            .toString().getBytes("UTF-8"));
                    os.flush();
                    os.close();
                    c.getResponseCode();
                } catch (Exception ignore) { }
            }
        }, "ds-cloud-del").start();
    }


    // ================================================================ 通用

    /** 简单可复用的字节输出（避免 java.io.ByteArrayOutputStream 全限定名混乱） */
    private static final class ByteArrayOutputStreamRest extends java.io.ByteArrayOutputStream {
        @Override public void write(byte[] b) { super.write(b, 0, b.length); }
    }

    private static void status(Handler h, final Api.CB cb, final String s) {
        h.post(new Runnable() { @Override public void run() { cb.onStatus(s); } });
    }

    private static void fail(Handler h, final Api.CB cb, final String msg) {
        h.post(new Runnable() { @Override public void run() { cb.onError(msg); } });
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[2048];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
            r.close();
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 从错误响应提取可读信息 */
    private static String extractErr(String json) {
        try {
            JSONObject o = new JSONObject(json);
            int code = o.optInt("code", -1);
            String msg = o.optString("msg", "");
            if (code == 40002 || code == 40101 || code == 40102) return "登录已失效，请重新粘贴 userToken";
            if (code == 40301) return "安全验证未通过（PoW），请重试";
            if (msg.length() > 0) return code + " " + msg;
            JSONObject d = o.optJSONObject("data");
            if (d != null) {
                String bm = d.optString("biz_msg", "");
                if (bm.length() > 0) return d.optInt("biz_code", 0) + " " + bm;
            }
            return shorten(json);
        } catch (Exception e) {
            return shorten(json);
        }
    }

    private static String shorten(String s) {
        s = s.replace('\n', ' ').trim();
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
