# WatchPanel 手表控制中心 + 通知中心【已废弃 2026-11-10】

> **此方案已被否决并从手表卸载**（com.watch.toggles）。
> 它重做面板、靠 AssistBar 顶部感应条劫持手势——与"适配原生控制中心"的目标相悖。
> 新方案见 **`/AI/手表控制中心原生/`**：RRO 覆盖原生 SystemUI 资源，
> 顶部下滑仍是系统原生手势和面板，只把尺寸/列数改得适合 240x240 方屏。
> 本目录仅留档，勿再安装。

240×240 方屏手表原生下拉面板（Archos teemo / MTK / Android 7.1）。
替代 7.1 SystemUI 在方屏上布局糟糕的下拉快速设置与通知面板。

## v1.1（versionCode 2）：双页面板架构

**从屏幕最顶部下滑呼出**（由 AssistBar v1.2 顶部感应条触发，见其 README），
面板内**左右滑动切换两页**：

| 第 1 页 控制中心 | 第 2 页 通知中心 |
|---|---|
| 2×2 大开关：WiFi / 蓝牙 / 勿扰 / 亮度 | 通知列表（app 名 / 标题 / 内容 / 时间） |
| 顶栏标签「◉ 控制中心 / ◔ 通知」高亮指示当前页 | 点击跳转源 app（PendingIntent 优先，回退 launch intent） |
| 上滑 >60px 收起面板 | 「清空」按钮一键清除 |

- **手电格已删除**（v1.0 有）：本表无手电筒 LED，用户确认无此硬件
- **新增亮度四档循环**：低 30 / 中 80 / 高 150 / 最高 255，
  手动亮度模式 + `Settings.System.SCREEN_BRIGHTNESS` 写入
  （`WRITE_SETTINGS` 已 `appops set ... allow` 授权）
- **通知监听并入本 app**（`NotifyListener`，30 条环形缓冲），
  独立通知 app com.watch.notify 已卸载，避免功能重叠
- 勿扰 = `INTERRUPTION_FILTER_PRIORITY`（仅限闹钟，与用户既有用法一致）；
  授权引导自动跳系统设置页
- 开关状态实时反映（开=青边青字+深青底 / 关=灰边灰字），700ms 短轮询追平异步生效
- 返回键：通知页按返回先回控制页，再按才退出

## 交互手势

| 手势 | 功能 |
|---|---|
| 屏幕顶部下滑（AssistBar 感应条捕获） | 呼出面板 |
| 面板内左滑 | → 通知页 |
| 面板内右滑 | → 控制页 |
| 面板内上滑 >60px | 收起面板 |
| 点顶栏标签 | 直接切换两页 |

## 授权（装表后一次性）

```sh
adb shell settings put secure enabled_notification_listeners com.watch.toggles/.NotifyListener
adb shell appops set com.watch.toggles WRITE_SETTINGS allow
```

## 磁贴同步精简（adb 一条命令）
```sh
adb shell settings put secure sysui_qs_tiles wifi,bt,dnd,flashlight,battery
```
（原为 wifi,bt,cell,hotspot——含损坏的 hotspot 磁贴，误触会卡死手表，必须移除；
无 SIM 卡，cell/airplane 无用已砍）

## 构建
依赖复用 `/OpencodeTMP/手表DeepSeek/dl/`（android.jar API 25、r8.jar），
签名复用 `debug.keystore`（pass android / alias watchai）。

```sh
sh build.sh   # 6 步构建（aapt 生成 R.java → javac → d8 → aapt → zipalign → 签名）
adb install -r WatchToggles.apk
```

## 踩坑记录
- `View.setTag(key, value)` 的 key **必须是应用资源 id**（0x7f...），
  裸数字会抛 `IllegalArgumentException`——首版因此崩溃，已改用视图结构取子控件（getChildAt）。
  现版本 ids.xml 定义了 row_app/row_time/row_title/row_text 四个 id 供通知列表复用。
- 带 res 的项目必须 aapt -J 先生成 R.java 再 javac（6 步构建），无 res 项目 5 步即可。
