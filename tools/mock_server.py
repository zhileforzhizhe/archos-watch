#!/usr/bin/env python3
"""模拟 OpenAI 兼容的流式 chat/completions 接口，用于手表端到端测试"""
import json
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

REPLY = "收到！我是模拟接口，手表客户端的流式回复链路已打通。"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print("[mock] " + fmt % args, flush=True)

    def _read_body(self):
        n = int(self.headers.get("Content-Length", 0))
        return self.rfile.read(n) if n else b""

    def do_POST(self):
        body = self._read_body()
        auth = self.headers.get("Authorization", "")
        print("[mock] POST %s auth=%s body=%dB" % (self.path, auth, len(body)), flush=True)
        if not self.path.endswith("/chat/completions"):
            self.send_error(404)
            return
        if auth != "Bearer sk-test-mock":
            self.send_response(401)
            msg = json.dumps({"error": {"message": "无效的密钥（模拟）"}}).encode()
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(msg)))
            self.end_headers()
            self.wfile.write(msg)
            return

        req = json.loads(body)
        has_image = any(
            blk.get("type") == "image_url"
            for m in req.get("messages", [])
            if isinstance(m.get("content"), list)
            for blk in m["content"]
        )
        reply = ("[图片已收到，共%d字节消息体] " % len(body)) + REPLY if has_image else REPLY

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        # 逐字推送 SSE
        for ch in reply:
            delta = json.dumps({"choices": [{"delta": {"content": ch}}]}, ensure_ascii=False)
            self.wfile.write(("data: " + delta + "\n\n").encode())
            self.wfile.flush()
            time.sleep(0.02)
        self.wfile.write(b"data: [DONE]\n\n")
        self.wfile.flush()


if __name__ == "__main__":
    HTTPServer(("0.0.0.0", 8899), Handler).serve_forever()
