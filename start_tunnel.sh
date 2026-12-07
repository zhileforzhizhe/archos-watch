#!/bin/sh
# start_tunnel.sh — 一键启动手表 AI 隧道
# 前提：手表 (默认 192.168.162.36:5555，可用环境变量 WATCH_ADB 覆盖) 已开机、WiFi 在线、adb 调试开启
# 断线自动重连；停止：kill 对应 python3 进程
cd "$(dirname "$0")" || exit 1
exec python3 tools/host_relay.py
