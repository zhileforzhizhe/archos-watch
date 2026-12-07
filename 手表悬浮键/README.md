# AssistBar 手表悬浮辅助点

轻量返回键方案（Archos teemo 240×240，系统无实体返回键、无虚拟导航栏）。
替代 net.eztool.backbutton（13.5MB、功能杂）——本 app 仅 6MB 内存、12.8KB 体积。

## v1.2（versionCode 3）：顶部下拉感应条

屏幕最顶部新增 **14px 全宽透明感应条**（同样 `TYPE_ACCESSIBILITY_OVERLAY`，
层级 281000，高于状态栏 161000）：

- 从屏幕最顶**下滑 >34px** → 启动 WatchPanel 控制中心（com.watch.toggles/.PanelActivity）
- 感应条同时挡住系统那个在方屏上布局糟糕的下拉，杜绝误呼出
- 透明不可见，不遮挡状态栏内容

## v1.1（versionCode 2）：悬浮点配色修复

半透明白芯 0x99FFFFFF + 深色描边 0x99000000（3px）——
纯黑界面靠白芯可见、纯白界面靠黑边可见，任何背景双重保障。

## 交互（悬浮点，可拖动，半透明不挡内容）
| 手势 | 功能 |
|---|---|
| 单击 | 返回（GLOBAL_ACTION_BACK） |
| 双击 | 回桌面（GLOBAL_ACTION_HOME） |
| 长按 500ms | 最近任务（GLOBAL_ACTION_RECENTS） |
| 拖动 | 移动位置（滑动 >10px 阈值，与点击区分） |

## 实现
AccessibilityService + `TYPE_ACCESSIBILITY_OVERLAY` 悬浮层
（免 SYSTEM_ALERT_WINDOW 权限）。触摸反馈：按下变实心、松开变半透明。
单击/双击用 260ms postDelayed 区分。

## 启用（无障碍服务，需追加不能覆盖现有列表）
```sh
adb shell settings put secure enabled_accessibility_services \
  "现有服务:com.watch.assistbar/.AssistService"
adb shell settings put secure accessibility_enabled 1
```

## 构建与安装
```sh
sh build.sh    # 产物 AssistBar.apk（12.8KB），依赖复用 DeepSeek 项目构建链
adb install AssistBar.apk
# 然后按上面方式启用无障碍
```

## 应急恢复
旧返回键 net.eztool.backbutton 已**彻底卸载**（用户要求去除其悬浮窗，
曾出现 force-stop 后点图标复活的情形，最终 `pm uninstall --user 0` 根除）。
如需回退：`adb shell cmd package install-existing net.eztool.backbutton`。
