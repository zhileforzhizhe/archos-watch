package com.watch.deepseek;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.security.SecureRandom;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** chat.deepseek.com ASR WebSocket 客户端（纯 Java RFC6455，API 25 可用）。
 *  端点: wss://chat.deepseek.com/api/v0/asr/ws?preferred_language=auto&format=opus
 *  协议 2026-11 实弹逆向校准：
 *   - 握手仅标准 web 头 + Bearer token，无 PoW
 *   - 连接后服务器立即下发 {"type":"start","audio_id":...}
 *   - 音频 = 原始 opus 包（无 Ogg 封装）逐包 Binary 帧，20ms/包
 *   - 结束 = {"type":"finish","finish_reason":"done"}（取消为 cancel）
 *   - 服务器回 {"type":"ack",...}、{"type":"result","result":...}、{"type":"end","code":N,...}
 *   - code 0 成功 / 4 invalid_input / 10 no_audio
 *  注意：format=pcm 服务端路径已坏（10 种 PCM 变体全 invalid_input），必须 opus。 */
final class AsrClient {

    interface Listener {
        void onText(String msg);          // 服务器 text 帧（JSON）
        void onClosed();                  // 连接关闭（含服务器主动 end 后断开）
        void onError(String msg);         // 连接级错误
    }

    private static final String HOST = "chat.deepseek.com";
    private static final int PORT = 443;
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    private final Listener listener;
    private SSLSocket socket;
    private OutputStream out;
    private InputStream in;
    private static final SecureRandom MASK_RND = new SecureRandom();
    private final Object writeLock = new Object();
    private volatile boolean closed = false;
    private Thread readThread;

    AsrClient(Listener listener) { this.listener = listener; }

    /** 阻塞连接（在工作线程调用）。成功后自动开启读循环。 */
    void connect(String token, String format, String lang) throws IOException {
        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) f.createSocket();
        socket.connect(new InetSocketAddress(HOST, PORT), 15000);
        socket.setSoTimeout(0);                    // 读循环阻塞等待
        socket.startHandshake();
        out = new BufferedOutputStream(socket.getOutputStream(), 8192);
        in = new BufferedInputStream(socket.getInputStream(), 8192);

        // ---- HTTP/1.1 Upgrade 握手 ----
        SecureRandom rnd = new SecureRandom();
        byte[] kb = new byte[16];
        rnd.nextBytes(kb);
        String key = Base64.encodeToString(kb, Base64.NO_WRAP);
        ByteArrayOutputStream hs = new ByteArrayOutputStream(1024);
        StringBuilder sb = new StringBuilder();
        sb.append("GET /api/v0/asr/ws?preferred_language=").append(lang)
          .append("&format=").append(format).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(HOST).append("\r\n");
        sb.append("Upgrade: websocket\r\n");
        sb.append("Connection: Upgrade\r\n");
        sb.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        sb.append("Sec-WebSocket-Version: 13\r\n");
        sb.append("User-Agent: ").append(UA).append("\r\n");
        sb.append("Origin: https://").append(HOST).append("\r\n");
        sb.append("Referer: https://").append(HOST).append("/\r\n");
        sb.append("Accept-Language: zh-CN,zh;q=0.9\r\n");
        if (token != null && token.length() > 0)
            sb.append("Authorization: Bearer ").append(token).append("\r\n");
        sb.append("x-app-version: 2.0.3\r\n");
        sb.append("x-client-version: 2.0.3\r\n");
        sb.append("x-client-platform: web\r\n");
        sb.append("x-client-locale: zh_CN\r\n");
        sb.append("x-client-timezone-offset: 480\r\n");
        sb.append("\r\n");
        hs.write(sb.toString().getBytes("UTF-8"));
        out.write(hs.toByteArray());
        out.flush();

        // ---- 读握手响应（到空行）----
        String line;
        String statusLine = null;
        while ((line = readLine(in)) != null) {
            if (line.length() == 0) break;
            if (statusLine == null) statusLine = line;
        }
        if (statusLine == null || !statusLine.contains("101"))
            throw new IOException("握手失败: " + statusLine);

        // ---- 读循环 ----
        readThread = new Thread(new Runnable() {
            @Override public void run() { readLoop(); }
        }, "asr-read");
        readThread.start();
    }

    // ---------------------------------------------------------------- 发送

    /** 发送一个 opus 包（Binary 帧，客户端必须掩码） */
    void sendAudio(byte[] payload, int len) throws IOException {
        writeFrame(0x2, payload, len);
    }

    /** 发送文本帧（finish/cancel 事件） */
    void sendText(String text) throws IOException {
        writeFrame(0x1, text.getBytes("UTF-8"), -1);
    }

    private void writeFrame(int opcode, byte[] payload, int len) throws IOException {
        if (closed) throw new IOException("已关闭");
        if (len < 0) len = payload.length;
        synchronized (writeLock) {
            byte[] head = new byte[14];
            int hl = 0;
            head[hl++] = (byte) (0x80 | opcode);           // FIN + opcode
            byte[] mask = new byte[4];
            MASK_RND.nextBytes(mask);
            if (len <= 125) {
                head[hl++] = (byte) (0x80 | len);
            } else if (len <= 0xFFFF) {
                head[hl++] = (byte) (0x80 | 126);
                head[hl++] = (byte) (len >>> 8);
                head[hl++] = (byte) len;
            } else {
                head[hl++] = (byte) (0x80 | 127);
                for (int i = 7; i >= 0; i--) head[hl++] = (byte) (len >>> (8 * i));
            }
            System.arraycopy(mask, 0, head, hl, 4);
            hl += 4;
            out.write(head, 0, hl);
            // 掩码异或（分块做，避免每字节一次异或开销过大——此处量小无所谓）
            for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];
            out.write(payload, 0, len);
            out.flush();
        }
    }

    // ---------------------------------------------------------------- 接收

    private void readLoop() {
        try {
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((long) in.read() << 8) | in.read();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(mask, 4);
                }
                byte[] payload = new byte[(int) len];
                readFully(payload, (int) len);
                if (mask != null)
                    for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];

                switch (opcode) {
                    case 0x1:   // text
                        listener.onText(new String(payload, "UTF-8"));
                        break;
                    case 0x2:   // binary（ASR 下服务器不发，忽略）
                        break;
                    case 0x9:   // ping -> pong
                        synchronized (writeLock) {
                            out.write(0x8A); out.write(0x80);
                            out.write(payload, 0, Math.min(payload.length, 125));
                            out.flush();
                        }
                        break;
                    case 0x8:   // close
                        closed = true;
                        listener.onClosed();
                        return;
                    default:
                        break;
                }
            }
            closed = true;
            listener.onClosed();
        } catch (IOException e) {
            if (!closed) { closed = true; listener.onClosed(); }
        } catch (Throwable t) {
            closed = true;
            listener.onError(t.toString());
        }
    }

    private void readFully(byte[] buf, int n) throws IOException {
        int got = 0;
        while (got < n) {
            int r = in.read(buf, got, n - got);
            if (r < 0) throw new IOException("EOF");
            got += r;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return buf.size() == 0 ? null : buf.toString("UTF-8");
            if (prev == '\r' && b == '\n') break;
            if (b != '\r' && b != '\n') buf.write(b);
            prev = b;
        }
        return buf.toString("UTF-8");
    }

    // ---------------------------------------------------------------- 关闭

    void close() {
        closed = true;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) { }
    }
}
