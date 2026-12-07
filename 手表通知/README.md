# WatchNotify 手表通知中心

240×240 方屏手表原生通知中心（Archos teemo / MTK / Android 7.1）。
替代手机式下拉通知面板——240 方屏上下拉面板很难用，
本 app 让通知以手表原生列表呈现。

## 特性
- **NotificationListenerService** 静默收通知 → 轻量内存环形缓冲（上限 30 条）
- 列表每条：app 名（青色小字）+ 时间 | 标题（白）+ 内容（浅灰，最多 3 行）
- **点击条目跳转源 app**（优先通知的 contentIntent，无则 LaunchIntent）
- 顶栏「清空」按钮只清本地列表（不动状态栏通知）
- 列表页可见时每 2s 轻刷新（无常驻 receiver，后台零耗电）
- **内存设计**：不保留 StatusBarNotification（含 remoteViews 很重），
  只提取字符串 + PendingIntent，每条 ~500B，30 条 ≈ 15KB
- `nosensor` 锁方向

## 启用（通知监听授权，adb 一条命令）
```sh
adb install WatchNotify.apk
adb shell settings put secure enabled_notification_listeners \
  com.watch.notify/com.watch.notify.NotifyListener
```
7.1 的通知监听不能用 settings put 直接生效 bind？**可以**——
`enabled_notification_listeners` 写入后系统会自动 rebind（无需重启 app）。
若未生效，手表上打开「通知」app 会显示未授权引导文案。

## 构建
依赖复用 `/OpencodeTMP/手表DeepSeek/dl/`（android.jar API 25、r8.jar），
签名复用 `debug.keystore`（pass android / alias watchai）。

```sh
sh build.sh   # 产物 WatchNotify.apk（约 16.8KB，带 res/values/ids.xml）
```

## 架构
- `NotifyListener`：监听服务（静态 ArrayDeque 环形缓冲，进程内共享）
- `NotifyActivity`：列表页（ListView + ViewHolder tag 复用，2s 刷新）
