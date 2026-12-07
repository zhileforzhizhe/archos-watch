# WatchClock 手表时钟

240×240 方屏手表专用大数字时钟（Archos teemo / MTK / Android 7.1）。

## 特性
- **特大 HH:MM**（64sp sans-serif-light）+ 秒（跟随其下，青紫色）
- 日期星期（`M月d日 EEEE` 中文）
- 底部电量百分比 + 充电状态（ACTION_BATTERY_CHANGED 实时刷新）
- **纯黑背景**：OLED 不发光，省电 + 防烧屏
- 界面保持常亮（用户主动看时间场景合理），退出后系统超时接管
- `nosensor` 锁方向（本机加速度计轴向与面板不一致）

## 设计取舍
系统自带时钟（com.android.deskclock）是手机式多页布局，小屏上难用。
本 app 只做一件事：抬手看到时间/日期/电量。秒数刷新每秒一次 postDelayed，
onPause 移除回调，后台零耗电。

## 构建
依赖复用 `/OpencodeTMP/手表DeepSeek/dl/` 的 android.jar (API 25) 与 r8.jar，
签名复用 `debug.keystore`（pass android / alias watchai）。

```sh
sh build.sh   # 产物 WatchClock.apk（约 12.7KB）
```

## 安装
```sh
adb install WatchClock.apk
```
无权限需求，装完桌面（La2col）出现「时钟」图标。
