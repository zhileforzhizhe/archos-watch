#!/bin/sh
# ============================================================
# 手表 adb 恢复后的待执行清单（2026-11-10 夜间热点测试致 adbd 假死，
# 重启手表恢复 adb 后运行本脚本完成剩余部署）
# 用法：手表重启 → adb connect <手表IP>:5555 → sh 本脚本
# ============================================================
set -x
IP=${1:-192.168.162.249}
A="adb -s $IP:5555"

# 0. 连接
adb connect $IP:5555

# 1. 安装 La2col v26（现代图标桌面，原地升级保默认桌面设置）
$A install -r /AI/手表桌面/La2col.apk

# 1b. 安装手表时钟 + 手表图库 + 手表通知中心（新自研 app）
$A install /AI/手表时钟/WatchClock.apk
$A install /AI/手表图库/WatchGallery.apk
$A install /AI/手表通知/WatchNotify.apk
$A shell "pm grant com.watch.gallery android.permission.READ_EXTERNAL_STORAGE"

# 1c. 启用手表通知监听（追加式检查，避免覆盖其他监听器）
NLS=$($A shell "settings get secure enabled_notification_listeners" | tr -d '\r')
case "$NLS" in
    *com.watch.notify*) : ;;
    null|"") $A shell "settings put secure enabled_notification_listeners com.watch.notify/.NotifyListener" ;;
    *) $A shell "settings put secure enabled_notification_listeners $NLS:com.watch.notify/.NotifyListener" ;;
esac

# 2. 确认默认桌面（若重启后 HOME 弹选择框则重设）
$A shell "su -c 'cmd package set-home-activity cn.lalaki/a.a'"

# 3. 防烧屏：灭屏超时折中 60 秒（原 30 秒可能被您嫌短改回 9999999，
#    9999999=2.8小时常亮有烧屏风险，60 秒折中）
$A shell "settings put system screen_off_timeout 60000"

# 4. 确认 AssistBar 无障碍自启（手表重启后无障碍服务一般保留，
#    若未自启则重新启用——这是返回键，没有它手表无法返回！）
$A shell "settings get secure enabled_accessibility_services"
# 若输出不含 com.watch.assistbar/.AssistService 则执行：
$A shell "settings put secure enabled_accessibility_services com.watch.assistbar/.AssistService"
$A shell "settings put secure accessibility_enabled 1"

# 5. 快速设置磁贴精简（砍掉热点等手表用不到的手机式磁贴）
$A shell "settings put secure sysui_qs_tiles wifi,bt,dnd,flashlight,battery,airplane"

# 6. 相机实拍验证（可选）：打开 WearCam 应显示「分辨率 3264x2448」
$A shell "am start -n com.watch.wearcam/.CamActivity"

# 6b. 流畅度优化：手动 TRIM 闪存（小设备长期使用 IO 退化的对症手段）
#     + 诊断快照（swap / LMK 参数 / procstats 后台大户）
$A shell "sm fstrim" || $A shell "su -c 'sm fstrim'"
$A shell "cat /proc/swaps; cat /sys/module/lowmemorykiller/parameters/minfree 2>/dev/null"
$A shell "dumpsys procstats --hours 6 2>/dev/null | tail -25"

# 7. 快速体检
$A shell "dumpsys window windows | grep mCurrentFocus"
$A shell "dumpsys meminfo | grep -E 'lalaki|assistbar|wearcam|deepseek'"
