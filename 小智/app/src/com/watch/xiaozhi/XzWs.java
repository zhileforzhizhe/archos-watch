package com.watch.xiaozhi;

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

/** 小智 WebSocket 客户端（纯 Java RFC6455，无第三方依赖，API 24 可用）。
 *  连接 wss://api.tenclass.net/xiaozhi/v1/（URL 由 OTA 接口下发），
 *  握手头：Authorization / Protocol-Version / Device-Id / Client-Id。
 *  文本帧 = JSON 控制/状态消息；二进制帧 = Opus 音频（双向）。 */
final class XzWs {

    interface Listener {
        void onText(String json);
        void onBinary(byte[] data, int len);
        void onClosed();
        void onError(String msg);
    }

    private final Listener listener;
    private SSLSocket socket;
    private OutputStream out;
    private InputStream in;
    private static final SecureRandom MASK_RND = new SecureRandom();
    private final Object writeLock = new Object();
    private volatile boolean closed = false;

    XzWs(Listener listener) { this.listener = listener; }

    /** 解析 wss://host[:port]/path。仅支持 wss（官方服务器）。 */
    private static String[] parseUrl(String url) throws IOException {
        if (!url.startsWith("wss://")) throw new IOException("仅支持 wss: " + url);
        String rest = url.substring(6);
        int slash = rest.indexOf('/');
        String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
        String path = slash >= 0 ? rest.substring(slash) : "/";
        int colon = hostPort.indexOf(':');
        String host = colon >= 0 ? hostPort.substring(0, colon) : hostPort;
        int port = colon >= 0 ? Integer.parseInt(hostPort.substring(colon + 1)) : 443;
        return new String[]{host, String.valueOf(port), path};
    }

    /** 阻塞连接（工作线程调用）。成功后自动开启读循环。 */
    void connect(String url, String token, String deviceId, String clientId)
            throws IOException {
        String[] hp = parseUrl(url);
        String host = hp[0], path = hp[2];
        int port = Integer.parseInt(hp[1]);

        SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
        socket = (SSLSocket) f.createSocket();
        socket.connect(new InetSocketAddress(host, port), 15000);
        socket.setSoTimeout(0);
        socket.startHandshake();
        out = new BufferedOutputStream(socket.getOutputStream(), 8192);
        in = new BufferedInputStream(socket.getInputStream(), 8192);

        byte[] kb = new byte[16];
        MASK_RND.nextBytes(kb);
        String key = android.util.Base64.encodeToString(kb, android.util.Base64.NO_WRAP);
        StringBuilder sb = new StringBuilder(512);
        sb.append("GET ").append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(host).append("\r\n");
        sb.append("Upgrade: websocket\r\n");
        sb.append("Connection: Upgrade\r\n");
        sb.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        sb.append("Sec-WebSocket-Version: 13\r\n");
        sb.append("Authorization: Bearer ").append(token).append("\r\n");
        sb.append("Protocol-Version: 1\r\n");
        sb.append("Device-Id: ").append(deviceId).append("\r\n");
        sb.append("Client-Id: ").append(clientId).append("\r\n");
        sb.append("User-Agent: Mozilla/5.0\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.flush();

        String line, statusLine = null;
        while ((line = readLine(in)) != null) {
            if (line.length() == 0) break;
            if (statusLine == null) statusLine = line;
        }
        if (statusLine == null || !statusLine.contains("101"))
            throw new IOException("WS 握手失败: " + statusLine);

        Thread t = new Thread(new Runnable() {
            @Override public void run() { readLoop(); }
        }, "xz-ws-read");
        t.start();
    }

    // ---------------------------------------------------------------- 发送

    /** 发送 JSON 文本帧 */
    void sendText(String json) throws IOException {
        writeFrame(0x1, json.getBytes("UTF-8"));
    }

    /** 发送二进制音频帧（opus 包） */
    void sendBinary(byte[] payload, int len) throws IOException {
        writeFrame(0x2, java.util.Arrays.copyOf(payload, len));
    }

    private void writeFrame(int opcode, byte[] payload) throws IOException {
        if (closed) throw new IOException("已关闭");
        int len = payload.length;
        synchronized (writeLock) {
            ByteArrayOutputStream frame = new ByteArrayOutputStream(len + 14);
            frame.write(0x80 | opcode);
            byte[] mask = new byte[4];
            MASK_RND.nextBytes(mask);
            if (len <= 125) {
                frame.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                frame.write(0x80 | 126);
                frame.write(len >>> 8); frame.write(len);
            } else {
                frame.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) frame.write(len >>> (8 * i));
            }
            frame.write(mask, 0, 4);
            for (int i = 0; i < len; i++) payload[i] ^= mask[i & 3];
            frame.write(payload, 0, len);
            out.write(frame.toByteArray());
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
                    case 0x1:
                        listener.onText(new String(payload, "UTF-8"));
                        break;
                    case 0x2:
                        listener.onBinary(payload, (int) len);
                        break;
                    case 0x9:   // ping -> pong
                        synchronized (writeLock) {
                            out.write(0x8A);
                            out.write(0x80);   // 空 payload pong（掩码标志置位无数据可掩）
                            out.flush();
                        }
                        break;
                    case 0x8:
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

    boolean isClosed() { return closed; }

    void close() {
        closed = true;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) { }
    }
}
