#!/bin/sh
# ============================================================
# SystemUI 原生下拉面板 RRO 覆盖包 —— 构建脚本
# 产物：SystemUIWatchOverlay.apk（无代码，仅覆盖少量资源）
#
# 用法：sh build.sh
#
# 依赖：
#   aapt / zipalign / apksigner (Debian)
#   /OpencodeTMP/手表SystemUI/framework-res.apk   （从手表拉的 N7.1 framework 资源，
#       提供内部 attr 如 targetPackage，公开 android.jar 没有）
#   /OpencodeTMP/手表SystemUI/keys/platform.pk8 + platform.x509.pem
#       （AOSP 平台测试密钥，与手表 SystemUI 签名一致）
#
# 原理：
#   Nougat 的 PMS 要求 overlay 与 target 同签名才能在开机扫描时应用
#   （debug key 会被忽略），因此必须用 platform 测试密钥签名。
# ============================================================
set -e
cd "$(dirname "$0")"

SYSUI=/OpencodeTMP/手表SystemUI
FR=$SYSUI/framework-res.apk
PK8=$SYSUI/keys/platform.pk8
PEM=$SYSUI/keys/platform.x509.pem
[ -f "$FR" ] || { echo "缺少 $FR（adb pull /system/framework/framework-res.apk）"; exit 1; }

echo "[1/3] aapt 打包资源（-I 用 framework-res，因 isStatic/targetPackage 是内部 attr）..."
aapt package -f -M overlay/AndroidManifest.xml -S overlay/res \
     -I "$FR" -F SystemUIWatchOverlay-unsigned.apk

echo "[2/3] zipalign..."
rm -f SystemUIWatchOverlay.apk SystemUIWatchOverlay-debug.apk
zipalign -f 4 SystemUIWatchOverlay-unsigned.apk SystemUIWatchOverlay-aligned.apk

echo "[3/3] 签名..."
if [ -f "$PK8" ] && [ -f "$PEM" ]; then
    # 正式版：platform 测试密钥（与 SystemUI 同签名，开机扫描可被 PMS 采纳）
    apksigner sign --key "$PK8" --cert "$PEM" SystemUIWatchOverlay-aligned.apk
    mv SystemUIWatchOverlay-aligned.apk SystemUIWatchOverlay.apk
    echo "已用 platform 测试密钥签名（开机生效版）"
else
    # 后备：debug key（仅供手动 idmap 实验用，开机扫描会被 PMS 忽略）
    KS=/OpencodeTMP/手表DeepSeek/debug.keystore
    apksigner sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
        --ks-key-alias watchai SystemUIWatchOverlay-aligned.apk
    mv SystemUIWatchOverlay-aligned.apk SystemUIWatchOverlay.apk
    echo "警告：缺少 platform 密钥，已退回 debug 签名（仅实验用）"
fi
rm -f SystemUIWatchOverlay-unsigned.apk

echo "--- 校验 ---"
aapt d badging SystemUIWatchOverlay.apk 2>/dev/null | head -2
aapt d resources SystemUIWatchOverlay.apk 2>/dev/null | grep 'spec resource'
apksigner verify --print-certs SystemUIWatchOverlay.apk 2>/dev/null | grep 'MD5'
echo "构建完成：$(pwd)/SystemUIWatchOverlay.apk ($(stat -c%s SystemUIWatchOverlay.apk) bytes)"
