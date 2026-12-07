package com.watch.deepseek;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Enumeration;

/** 网页授权登录：手表上起一个临时 HTTP 接收服务（端口 8718）。
 *  用户在电脑/手机浏览器登录 chat.deepseek.com 后，地址栏或控制台运行：
 *    location="http://<手表IP>:8718/t?k="+encodeURIComponent(
 *        JSON.parse(localStorage.getItem("userToken")).value)
 *  浏览器页面会跳转到手表，userToken 自动存入手表应用，无需手动复制粘贴。
 *  端口仅在本界面打开期间监听，离开即关。 */
public class LoginActivity extends Activity {

    public static final int PORT = 8718;

    private ServerSocket server;
    private volatile boolean running = true;
    private TextView statusText;
    private TextView addrText;
    private boolean gotToken = false;

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ChatStore.applyOrientationLock(this);   // v1.8.2：方向锁定
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        buildUi();
        startServer();
    }

    private void buildUi() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(14), dp(10), dp(14), dp(10));

        TextView title = new TextView(this);
        title.setText("网页授权登录");
        title.setTextColor(0xFF4D6BFE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        col.addView(title, new LinearLayout.LayoutParams(-2, -2));

        statusText = new TextView(this);
        statusText.setText("● 等待授权…");
        statusText.setTextColor(0xFFE8EAF0);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusText.setGravity(Gravity.CENTER);
        statusText.setLineSpacing(0, 1.1f);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, -2);
        sl.topMargin = dp(10);
        col.addView(statusText, sl);

        addrText = new TextView(this);
        addrText.setText(getWatchIp() + ":" + PORT);
        addrText.setTextColor(0xFF4D6BFE);
        addrText.setTypeface(Typeface.DEFAULT_BOLD);
        addrText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        addrText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(-1, -2);
        al.topMargin = dp(4);
        col.addView(addrText, al);

        TextView hint = new TextView(this);
        hint.setText("在电脑或手机浏览器上\n"
                + "登录 chat.deepseek.com，\n"
                + "再访问上面的地址\n"
                + "即可看到授权指引。\n"
                + "完成后返回此页查看结果。");
        hint.setTextColor(0xFF9AA0AA);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hint.setGravity(Gravity.CENTER);
        hint.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(-1, -2);
        hl.topMargin = dp(10);
        col.addView(hint, hl);

        TextView done = new TextView(this);
        done.setText("返回");
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        done.setTextColor(0xFFFFFFFF);
        done.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF4D6BFE);
        g.setCornerRadius(dp(20));
        done.setBackground(g);
        done.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(-1, dp(42));
        dl.topMargin = dp(12);
        col.addView(done, dl);

        setContentView(col);
    }

    // ---------------------------------------------------------------- HTTP 接收

    private void startServer() {
        final String ip = getWatchIp();
        if (ip.startsWith("未连")) {
            statusText.setText("✗ 未连接 WiFi，无法授权");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    server = new ServerSocket(PORT, 4, InetAddress.getByName("0.0.0.0"));
                    while (running) {
                        Socket sock = server.accept();   // 阻塞；close() 会抛出退出
                        if (!running) { try { sock.close(); } catch (Exception ignore) { } return; }
                        handle(sock);
                    }
                } catch (Exception e) {
                    if (running) {
                        final String m = e.getMessage();
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                statusText.setText("✗ 授权服务异常：" + (m == null ? "" : m));
                                statusText.setTextColor(0xFFFF7A7A);
                            }
                        });
                    }
                }
            }
        }, "login-server").start();
    }

    private void handle(Socket sock) {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), "UTF-8"));
            String reqLine = in.readLine();
            if (reqLine == null) { sock.close(); return; }
            // 读完 headers
            String h;
            while ((h = in.readLine()) != null && h.length() > 0) { }
            // 请求行形如 "GET /t?k=xxx HTTP/1.1"：取两个空格之间的部分
            String path = reqLine.contains(" ") ? reqLine.substring(reqLine.indexOf(' ') + 1) : "/";
            int sp = path.indexOf(' ');
            if (sp >= 0) path = path.substring(0, sp);   // 去掉尾部 " HTTP/1.1"
            int q = path.indexOf('?');
            String query = q >= 0 ? path.substring(q + 1) : "";
            path = q >= 0 ? path.substring(0, q) : path;

            if (path.startsWith("/t")) {
                String k = param(query, "k");
                final String token = SettingsActivity.unwrapToken(k);
                if (token.length() > 0) {
                    ChatStore.saveUserToken(this, token);
                    ChatStore.clearWebSession(this);
                    gotToken = true;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            statusText.setText("● 已收到凭证，正在验证…");
                            statusText.setTextColor(0xFFE8EAF0);
                        }
                    });
                    DeepSeekWeb.verifyToken(this, token, new DeepSeekWeb.VerifyCB() {
                        @Override public void onResult(boolean ok, String err) {
                            runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    if (ok) {
                                        statusText.setText("✓ 官方账号登录成功\n可以返回使用官方模式了");
                                        statusText.setTextColor(0xFF5AC868);
                                        toast("官方账号已登录");
                                    } else {
                                        statusText.setText("已收到凭证，但验证未通过\n（可返回重试或检查网络）");
                                        statusText.setTextColor(0xFFFFB84D);
                                    }
                                }
                            });
                        }
                    });
                    respond(sock, htmlOk());
                } else {
                    respond(sock, htmlErr("未收到有效凭证"));
                }
            } else {
                // 浏览器直接访问：显示授权指引页（手机浏览器上也可看）
                respond(sock, htmlGuide(getWatchIp()));
            }
        } catch (Exception ignore) {
            try { sock.close(); } catch (Exception ignore2) { }
        }
    }

    private void respond(Socket sock, String body) {
        try {
            byte[] b = body.getBytes("UTF-8");
            OutputStream os = sock.getOutputStream();
            os.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                    + "Content-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
            os.write(b);
            os.flush();
            sock.close();
        } catch (Exception ignore) { }
    }

    private String param(String query, String key) {
        for (String p : query.split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) {
                try {
                    return URLDecoder.decode(p.substring(eq + 1), "UTF-8").trim();
                } catch (Exception e) {
                    return p.substring(eq + 1).trim();
                }
            }
        }
        return "";
    }

    // ---------------------------------------------------------------- IP

    /** 取手表 WiFi IPv4（NetworkInterface 枚举，无需权限） */
    private String getWatchIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (name == null || !(name.startsWith("wlan") || name.startsWith("eth"))) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a.getAddress().length == 4) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignore) { }
        return "未连接WiFi";
    }

    // ---------------------------------------------------------------- HTML

    private String htmlHead(String title) {
        return "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>" + title + "</title></head>"
                + "<body style='font-family:system-ui,sans-serif;max-width:560px;margin:2em auto;padding:0 1em;line-height:1.6'>";
    }

    /** 授权指引页（浏览器直接访问手表地址时显示） */
    private String htmlGuide(String ip) {
        String cmd = "location=\"http://" + ip + ":" + PORT
                + "/t?k=\"+encodeURIComponent(JSON.parse(localStorage.getItem(\"userToken\")).value)";
        return htmlHead("手表授权") + "<h2>手表授权登录</h2>"
                + "<p>第 1 步：在这个浏览器里先登录 <b>chat.deepseek.com</b>（没登录请先登录）。</p>"
                + "<p>第 2 步：登录后，在 <b>chat.deepseek.com 页面</b>按 F12 打开控制台，粘贴运行下面这行（长按或双击可全选）：</p>"
                + "<textarea readonly style='width:100%;height:6em;font-size:13px' onclick='this.select()'>"
                + cmd + "</textarea>"
                + "<p>运行后页面会跳转回来，手表即完成授权。</p>"
                + "<p style='color:#888'>原理：把本浏览器保存的 userToken 通过局域网直接传给手表，"
                + "全程不经过第三方服务器。</p></body></html>";
    }

    private String htmlOk() {
        return htmlHead("授权成功") + "<h2>✓ 已传入手表</h2>"
                + "<p>userToken 已送达手表，验证结果请看手表屏幕。</p></body></html>";
    }

    private String htmlErr(String msg) {
        return htmlHead("授权失败") + "<h2>✗ " + msg + "</h2>"
                + "<p>请确认已登录 chat.deepseek.com 后重试。</p></body></html>";
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignore) { }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
