package com.watch.xiaozhi;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 小智官方服务器接入：OTA 拉配置 + 激活流程（对齐 py-xiaozhi / xiaozhi-esp32 实现）。
 *
 *  1. POST https://api.tenclass.net/xiaozhi/ota/
 *     头：Device-Id（MAC）/ Client-Id（UUID）/ Activation-Version
 *     体：{"application":{"version":..,"elf_sha256":hmacKey},"board":{"type":..,"name":..,"ip":..,"mac":..}}
 *     回：{"websocket":{"url","token"}, "activation":{"challenge","code","message"}?}
 *  2. 未激活 → 界面显示 code（6 位验证码），用户去 xiaozhi.me 控制台输入绑定；
 *     同时轮询 POST {ota}/activate
 *     体：{"Payload":{"algorithm":"hmac-sha256","serial_number","challenge","hmac"}} 直到 HTTP 200。 */
final class XzOta {

    static final String OTA_URL = "https://api.tenclass.net/xiaozhi/ota/";
    static final String APP_VERSION = "1.0.0";
    static final String BOARD_TYPE = "watch-xiaozhi";

    /** OTA 结果 */
    static class OtaResult {
        String wsUrl;       // wss://...
        String wsToken;     // Bearer token
        String challenge;   // 非空 = 需要激活
        String code;        // 激活验证码（界面显示）
        String message;     // 服务器提示
        boolean ok;
        String error;
    }

    private final Context ctx;
    private final SharedPreferences prefs;

    XzOta(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences("xz_identity", Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- 身份

    /** Device-Id：wlan0 真实 MAC；不可读则用持久化随机 MAC。 */
    String deviceId() {
        String id = prefs.getString("device_id", null);
        if (id != null) return id;
        String mac = readWlanMac();
        if (mac == null || mac.startsWith("02:00:00")) {
            SecureRandom r = new SecureRandom();
            byte[] b = new byte[6];
            r.nextBytes(b);
            b[0] = (byte) ((b[0] | 0x02) & 0xFE);   // 本地管理位，避开厂商位
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02x", b[i]));
            }
            mac = sb.toString();
        }
        prefs.edit().putString("device_id", mac).apply();
        return mac;
    }

    /** Client-Id：UUID，首次生成后持久化。 */
    String clientId() {
        String id = prefs.getString("client_id", null);
        if (id == null) {
            id = java.util.UUID.randomUUID().toString();
            prefs.edit().putString("client_id", id).apply();
        }
        return id;
    }

    String serialNumber() {
        String sn = prefs.getString("serial", null);
        if (sn == null) {
            sn = deviceId().replace(":", "").toUpperCase(java.util.Locale.US);
            prefs.edit().putString("serial", sn).apply();
        }
        return sn;
    }

    /** hmac_key：随机 32 字节 hex，持久化（OTA 里当 elf_sha256 上报，激活时签名 challenge）。 */
    private String hmacKey() {
        String k = prefs.getString("hmac_key", null);
        if (k == null) {
            SecureRandom r = new SecureRandom();
            byte[] b = new byte[32];
            r.nextBytes(b);
            StringBuilder sb = new StringBuilder(64);
            for (byte x : b) sb.append(String.format("%02x", x));
            k = sb.toString();
            prefs.edit().putString("hmac_key", k).apply();
        }
        return k;
    }

    private static String readWlanMac() {
        File dir = new File("/sys/class/net");
        File[] nets = dir.listFiles();
        if (nets == null) return null;
        for (File n : nets) {
            String name = n.getName();
            if (name.equals("wlan0") || name.equals("eth0") || name.startsWith("wlan")) {
                try {
                    java.util.Scanner s = new java.util.Scanner(new File(n, "address"));
                    String mac = s.useDelimiter("\\A").next().trim().toLowerCase();
                    s.close();
                    if (mac.matches("([0-9a-f]{2}:){5}[0-9a-f]{2}")) return mac;
                } catch (Exception ignored) { }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- OTA

    /** 拉取 OTA 配置（阻塞，工作线程调用）。 */
    OtaResult fetchOta() {
        OtaResult r = new OtaResult();
        try {
            String mac = deviceId();
            JSONObject body = new JSONObject();
            body.put("application", new JSONObject()
                    .put("version", APP_VERSION)
                    .put("elf_sha256", hmacKey()));
            body.put("board", new JSONObject()
                    .put("type", BOARD_TYPE)
                    .put("name", "watch-xiaozhi")
                    .put("ip", localIp())
                    .put("mac", mac));
            JSONObject resp = postJson(OTA_URL, null, body,
                    "Device-Id", mac, "Client-Id", clientId(),
                    "Activation-Version", APP_VERSION,
                    "Accept-Language", "zh-CN");
            JSONObject ws = resp.optJSONObject("websocket");
            if (ws != null) {
                r.wsUrl = ws.optString("url", null);
                r.wsToken = ws.optString("token", "test-token");
                if (r.wsToken == null || r.wsToken.isEmpty()) r.wsToken = "test-token";
            }
            JSONObject act = resp.optJSONObject("activation");
            if (act != null) {
                r.challenge = act.optString("challenge", null);
                r.code = act.optString("code", null);
                r.message = act.optString("message", "请登录 xiaozhi.me 控制台，输入验证码绑定设备");
            }
            if (r.wsUrl == null) {
                r.error = "OTA 未返回 websocket url";
            } else {
                r.ok = true;
            }
        } catch (Exception e) {
            r.error = e.toString();
        }
        return r;
    }

    /** 激活轮询一次（阻塞，工作线程调用）。返回 true=已激活。 */
    boolean activateOnce(String challenge) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey().getBytes("UTF-8"), "HmacSHA256"));
            byte[] sig = mac.doFinal(challenge.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : sig) sb.append(String.format("%02x", b));

            JSONObject payload = new JSONObject().put("Payload", new JSONObject()
                    .put("algorithm", "hmac-sha256")
                    .put("serial_number", serialNumber())
                    .put("challenge", challenge)
                    .put("hmac", sb.toString()));
            String actUrl = OTA_URL.endsWith("/") ? OTA_URL + "activate" : OTA_URL + "/activate";
            HttpURLConnection c = (HttpURLConnection) new URL(actUrl).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Activation-Version", "2");
            c.setRequestProperty("Device-Id", deviceId());
            c.setRequestProperty("Client-Id", clientId());
            byte[] data = payload.toString().getBytes("UTF-8");
            OutputStream os = c.getOutputStream();
            os.write(data);
            os.close();
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- HTTP 工具

    private static JSONObject postJson(String url, JSONObject bodyIfGetNull,
                                       JSONObject body, String... headers) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000);
        c.setReadTimeout(10000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        for (int i = 0; i + 1 < headers.length; i += 2)
            c.setRequestProperty(headers[i], headers[i + 1]);
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes("UTF-8"));
        os.close();
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code + " @ " + url);
        InputStream is = c.getInputStream();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = is.read(b)) > 0) buf.write(b, 0, n);
        is.close();
        c.disconnect();
        String s = new String(buf.toByteArray(), "UTF-8");
        return new JSONObject(s);
    }

    private static String localIp() {
        try {
            java.net.DatagramSocket s = new java.net.DatagramSocket();
            s.connect(java.net.InetAddress.getByName("8.8.8.8"), 80);
            String ip = s.getLocalAddress().getHostAddress();
            s.close();
            return ip;
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }
}
