#!/usr/bin/env python3
"""【已废弃 · 留档】raw-socket adb reverse 脚本。

排障结论（2026-11-09）：手表 MTK adbd 处理 reverse:forward 时一律返回
FAIL "more than one device/emulator"，错误来自设备端（strace 实锤请求
已送达手表并收到其 FAIL），属老款 adbd 已知缺陷（scrcpy#5/#900 同款），
主机侧无法修复。隧道方案已改用 relay/wrelay.c + tools/host_relay.py。
用法（历史）：adb_reverse.py add <port> | remove <port> | list
"""
"""绕过 Debian adb 客户端 reverse 子命令的 bug（"more than one device"）。
按 strace 出的现代 smart-socket 协议直接与 adb 服务器(127.0.0.1:5037)通信：
  1) host:version
  2) host:tport:serial:<serial>     # 选择传输（现代写法）
  3) reverse:forward:<remote>;<local> / reverse:killforward:<remote> / reverse:list-forward
用法：adb_reverse.py add <port> | remove <port> | list
"""
import socket
import sys

HOST = "127.0.0.1"
PORT = 5037
SERIAL = "192.168.0.36:5555"


def send_msg(sock, payload):
    sock.sendall(("%04x" % len(payload)).encode() + payload.encode())


def recv_exact(sock, n):
    data = b""
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise EOFError("connection closed")
        data += chunk
    return data


def read_reply(sock, expect_payload=True):
    """读 4 字节状态；FAIL 必带负载，OKAY 的负载可选（短超时探测）"""
    status = recv_exact(sock, 4)
    if status == b"FAIL":
        n = int(recv_exact(sock, 4), 16)
        return "FAIL", recv_exact(sock, n).decode(errors="replace")
    if status != b"OKAY":
        return "PROTO", status.decode(errors="replace")
    if not expect_payload:
        return "OKAY", ""
    # OKAY：负载可能带 4 位十六进制长度前缀，也可能没有——短超时探测
    sock.settimeout(1.0)
    try:
        hdr = b""
        while len(hdr) < 4:
            chunk = sock.recv(4 - len(hdr))
            if not chunk:
                raise EOFError
            hdr += chunk
        sock.settimeout(None)
        n = int(hdr, 16)
        if n > 0:
            return "OKAY", recv_exact(sock, n).decode(errors="replace")
        return "OKAY", ""
    except (socket.timeout, EOFError, ValueError):
        sock.settimeout(None)
        return "OKAY", "(无负载)"


def main():
    action = sys.argv[1] if len(sys.argv) > 1 else "list"
    port = sys.argv[2] if len(sys.argv) > 2 else "8717"

    s = socket.create_connection((HOST, PORT), timeout=15)

    send_msg(s, "host:version")
    st, payload = read_reply(s)
    if st != "OKAY":
        print("host:version 失败:", st, payload)
        sys.exit(1)

    send_msg(s, "host:tport:serial:" + SERIAL)
    st, payload = read_reply(s, expect_payload=False)
    if st != "OKAY":
        print("tport 选择失败:", st, payload)
        sys.exit(1)

    if action == "add":
        cmd = "reverse:forward:tcp:%s;tcp:%s" % (port, port)
    elif action == "remove":
        cmd = "reverse:killforward:tcp:%s" % port
    elif action == "list":
        cmd = "reverse:list-forward"
    else:
        print("用法: adb_reverse.py add|remove|list [port]")
        sys.exit(2)

    send_msg(s, cmd)
    st, payload = read_reply(s)
    print("结果:", st, repr(payload) if payload else "(空)")
    s.close()
    sys.exit(0 if st == "OKAY" else 1)


if __name__ == "__main__":
    main()
