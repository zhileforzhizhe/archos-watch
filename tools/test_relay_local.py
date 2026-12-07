#!/usr/bin/env python3
"""test_relay_local.py — 本地全链路协议测试（不碰手表）

模拟整条数据链路：
    假"应用"客户端 -> wrelay(本地 aarch64, 端口18718)
                  -> stdio 帧协议 -> host_relay.session 逻辑
                  -> 假 zysher(端口18717)
验证帧协议、双向转发、HTTP 流式响应全通。
"""
import socket
import struct
import subprocess
import sys
import threading
import time
import os

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "tools"))
import host_relay

WRELAY_BIN = "/OpencodeTMP/手表DeepSeek/wrelay_aarch64"
WRELAY_PORT = 18718     # 模拟手表端应用访问的端口
FAKE_Z_PORT = 18717     # 模拟 zysher

T_OPEN, T_DATA, T_CLOSE = 1, 2, 3


def fake_zysher():
    """模拟 zysher：回一个流式 HTTP 响应（分多块发，模拟 SSE）"""
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", FAKE_Z_PORT))
    srv.listen(4)
    while True:
        c, _ = srv.accept()
        threading.Thread(target=serve_one, args=(c,), daemon=True).start()


def serve_one(c):
    try:
        req = c.recv(65536)  # 读完请求（测试里一次到齐）
        body = b'{"ok":true,"msg":"\xe4\xbd\xa0\xe5\xa5\xbd\xe4\xb8\x96\xe7\x95\x8c"}'
        hdr = b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" \
              b"Content-Length: %d\r\nConnection: close\r\n\r\n" % len(body)
        # 分 3 块发送，模拟流式
        for chunk in (hdr[:20], hdr[20:], body[:10]):
            c.sendall(chunk)
            time.sleep(0.05)
        c.sendall(body[10:])
    except OSError:
        pass
    finally:
        try:
            c.shutdown(socket.SHUT_WR)
        except OSError:
            pass
        c.close()


def main():
    threading.Thread(target=fake_zysher, daemon=True).start()
    time.sleep(0.3)

    # 让 driver 的 session 连到假 zysher
    host_relay.ZYSHER_PORT = FAKE_Z_PORT

    proc = subprocess.Popen([WRELAY_BIN, str(WRELAY_PORT)],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    threading.Thread(target=host_relay.session, args=(proc,), daemon=True).start()
    time.sleep(0.3)

    # ---- 模拟手表应用：发 HTTP 请求 ----
    c = socket.create_connection(("127.0.0.1", WRELAY_PORT), timeout=10)
    req = b"POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\n" \
          b"Content-Type: application/json\r\nContent-Length: 13\r\n\r\n" \
          b'{"q":"hello"}'
    c.sendall(req)
    c.shutdown(socket.SHUT_WR)

    resp = b""
    c.settimeout(10)
    while True:
        data = c.recv(65536)
        if not data:
            break
        resp += data
    c.close()

    ok = (b"200 OK" in resp and b'"ok":true' in resp
          and "你好世界".encode() in resp)
    print("响应 %d 字节，校验: %s" % (len(resp), "通过" if ok else "失败"))
    if not ok:
        print(repr(resp[:500]))
        proc.kill()
        sys.exit(1)

    # ---- 第二个请求（验证串行 accept 循环） ----
    c = socket.create_connection(("127.0.0.1", WRELAY_PORT), timeout=10)
    c.sendall(req)
    c.shutdown(socket.SHUT_WR)
    resp2 = b""
    while True:
        data = c.recv(65536)
        if not data:
            break
        resp2 += data
    c.close()
    ok2 = b"200 OK" in resp2
    print("第二个请求 %d 字节，串行循环: %s" % (len(resp2), "通过" if ok2 else "失败"))

    proc.kill()
    sys.exit(0 if (ok and ok2) else 1)


if __name__ == "__main__":
    main()
