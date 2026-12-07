#!/usr/bin/env python3
"""host_relay.py — 手表 AI 隧道·主机端驱动

背景：Archos teemo 手表 (MTK Android 7.1.1) 的 adbd 有设备端 bug，
adb reverse 一律报 "more than one device/emulator"（scrcpy#5/#900 同款）。
本驱动与手表端 wrelay 配合，用 `adb exec-out` 的 stdio 通道替代 reverse：

    手表应用 -> 127.0.0.1:8717 (wrelay 监听)
             -> adb exec-out stdio 帧协议
             -> 本驱动 -> 127.0.0.1:8717 (zysher)

帧协议（与 wrelay.c 一致，大端）：[1B type][4B len][payload]
    1=OPEN  2=DATA  3=CLOSE(发送方写方向结束)

用法：python3 host_relay.py
断线自动重连（手表 WiFi 休眠后恢复即自动续上）。
"""
import hashlib
import os
import socket
import struct
import subprocess
import sys
import threading
import time

SERIAL = os.environ.get("WATCH_ADB", "192.168.162.36:5555")
ZYSHER_HOST, ZYSHER_PORT = "127.0.0.1", 8717
WRELAY_REMOTE = "/data/local/tmp/wrelay"
HERE = os.path.dirname(os.path.abspath(__file__))
WRELAY_LOCAL = os.path.join(HERE, "..", "relay", "wrelay")

T_OPEN, T_DATA, T_CLOSE = 1, 2, 3


def log(msg):
    print("[tunnel] " + msg, flush=True)


def adb(*args, timeout=30):
    return subprocess.run(["adb", "-s", SERIAL, *args],
                          capture_output=True, timeout=timeout)


def ensure_device():
    """阻塞直到手表 adb 在线"""
    while True:
        r = adb("get-state", timeout=10)
        if r.returncode == 0 and r.stdout.strip() == b"device":
            return
        log("手表不在线，尝试 adb connect ...")
        subprocess.run(["adb", "connect", SERIAL], capture_output=True)
        time.sleep(5)


def push_wrelay():
    """按 md5 增量推送 wrelay"""
    need = True
    local_md5 = hashlib.md5(open(WRELAY_LOCAL, "rb").read()).hexdigest()
    r = adb("shell", "md5sum " + WRELAY_REMOTE, timeout=15)
    if r.returncode == 0:
        out = r.stdout.decode(errors="replace").split()[0] if r.stdout.split() else ""
        if out == local_md5:
            need = False
    if need:
        r = adb("push", WRELAY_LOCAL, WRELAY_REMOTE, timeout=60)
        if r.returncode != 0:
            raise RuntimeError("push wrelay 失败: " + r.stderr.decode(errors="replace"))
        adb("shell", "chmod 755 " + WRELAY_REMOTE)
        log("wrelay 已推送 (md5 %s...)" % local_md5[:8])


def read_exact(f, n):
    buf = b""
    while len(buf) < n:
        chunk = f.read(n - len(buf))
        if not chunk:
            raise EOFError("wrelay 通道关闭")
        buf += chunk
    return buf


def send_frame(p, ftype, payload=b""):
    p.stdin.write(bytes([ftype]) + struct.pack(">I", len(payload)) + payload)
    p.stdin.flush()


def relay_zysher_to_watch(proc, zsock, mygen, state):
    """zysher -> 手表 方向的转发线程。
    代数标记 state["gen"]：若期间手表已开了新连接（gen 变了），
    旧连接的收尾 CLOSE 帧不再发送，避免污染新连接。"""
    try:
        while True:
            data = zsock.recv(65536)
            if not data:
                break
            send_frame(proc, T_DATA, data)
    except OSError:
        pass
    finally:
        try:
            zsock.close()
        except OSError:
            pass
        if state["gen"] == mygen:
            try:
                send_frame(proc, T_CLOSE)
            except (BrokenPipeError, OSError, ValueError):
                pass


def session(proc):
    """一次 adb exec-out 会话：串行处理应用连接。

    帧序保证：wrelay 在上一连接收尾（app EOF 且收到本端 CLOSE）
    之后才会 accept 并发出下一个 OPEN，因此帧流天然有序。"""
    state = {"gen": 0}
    zsock = None
    while True:
        ftype = read_exact(proc.stdout, 1)[0]
        if ftype == T_OPEN:
            read_exact(proc.stdout, 4)   # 长度恒为 0，读掉
            # 防御：若旧连接还挂着（时序异常），直接关掉
            if zsock is not None:
                try:
                    zsock.close()
                except OSError:
                    pass
            zsock = socket.create_connection((ZYSHER_HOST, ZYSHER_PORT), timeout=10)
            zsock.settimeout(None)
            state["gen"] += 1
            threading.Thread(target=relay_zysher_to_watch,
                             args=(proc, zsock, state["gen"], state),
                             daemon=True).start()
        elif ftype == T_DATA:
            length = struct.unpack(">I", read_exact(proc.stdout, 4))[0]
            data = read_exact(proc.stdout, length) if length else b""
            if zsock is not None:
                try:
                    zsock.sendall(data)
                except OSError:
                    pass  # zysher 断了由 relay 线程收尾
        elif ftype == T_CLOSE:
            read_exact(proc.stdout, 4)   # 长度恒为 0，读掉
            if zsock is not None:
                try:
                    zsock.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
        else:
            raise EOFError("未知帧类型 %d" % ftype)


def main():
    if not os.path.exists(WRELAY_LOCAL):
        log("找不到 %s，请先编译 wrelay" % WRELAY_LOCAL)
        sys.exit(1)
    log("驱动启动：手表=%s zysher=%s:%d" % (SERIAL, ZYSHER_HOST, ZYSHER_PORT))
    while True:
        try:
            ensure_device()
            push_wrelay()
            log("启动 wrelay 通道 ...")
            proc = subprocess.Popen(
                ["adb", "-s", SERIAL, "exec-out", WRELAY_REMOTE],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            try:
                session(proc)
            except (EOFError, OSError, ValueError) as e:
                log("通道结束（%s），3 秒后重建" % e)
            finally:
                proc.kill()
        except subprocess.TimeoutExpired:
            log("adb 命令超时，3 秒后重试")
        except KeyboardInterrupt:
            log("退出")
            return
        except Exception as e:
            log("异常：%r，3 秒后重试" % e)
        time.sleep(3)


if __name__ == "__main__":
    main()
