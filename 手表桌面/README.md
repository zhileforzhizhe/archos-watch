# La2col 手表桌面

基于开源 [lalakii/LaLauncher](https://github.com/lalakii/LaLauncher) 2.2（GPLv2）
修改的 240×240 方屏手表桌面。

## 本版改动（相对上游）
| 项 | 上游 | 本版 |
|---|---|---|
| 每行图标数 | `getTextSize()*7` 推算（240 屏 = 3 个挤） | **固定 2 个**（一屏 2 行共 4 个） |
| 图标大小 | 40px | **66px** |
| 应用名 | 可换行 | singleLine + ellipsize 省略 |
| 背景 | 壁纸主题（亮色渐变） | **纯黑**（OLED 不发光：省电 + 防烧屏） |
| 方向 | 跟随传感器 | `nosensor` 锁定（本机加速度计轴向与面板不一致） |
| 图标 | app 原始图标 | **代码绘制 Material 风格现代图标**（13 款：齿轮/听筒/表盘/信封/相机/气泡等；包名映射，匹配不到回退原图标） |
| 调试 | — | `LaDesk` 一行日志（query 数量与屏宽） |

## 版本
- v37（versionCode 37，2.2-watch2col17）：**种子双写竞态修复**
  - 症状：「系统应用」出现两个完全相同的文件夹（用户实测）。
  - 根因：v36 种子把文件夹数据和 sys_seeded 标记分两次 apply() 写盘，
    手表内存紧张进程恰死在两次之间 → 标记丢、文件夹在 → 重启又种一个。
  - 修复：①种子幂等（已存在同名不再种）②数据+标记同一次编辑原子提交
    ③loadFolders 同名文件夹自动合并去重（自愈已损坏数据）。
- v36（versionCode 36，2.2-watch2col16）：**文件夹交互全面修正**
  - 自定义文件夹格统一放主列表**末尾**（不再夹在核心应用后面）。
  - 「系统应用」降级为普通文件夹：首启一次性把系统应用收进名为
    「系统应用」的普通文件夹（sys_seeded 标记，只做一次，删了不会再生），
    之后与自建文件夹完全同权：可放应用、可移出、可改名、可删除。
  - 文件夹内长按应用不再直接移出，改弹菜单：
    「放在主屏」/「放入其他文件夹…」（其他文件夹列表 + ＋新建）。
  - 主屏长按应用 → 放入文件夹：列表含全部文件夹（含系统应用）。
- v35（versionCode 35，2.2-watch2col15）：**自定义文件夹**
  - 主屏长按应用 → 「放入文件夹…」：选已有文件夹或「＋新建文件夹」（名字自定，默认「文件夹N」，重名自动加后缀）。
  - 长按文件夹格 → 「重命名 / 删除文件夹」（删除后应用自动回主屏）。
  - 自定义文件夹内长按应用 → 移出（空文件夹自动消失）。
  - 「系统应用」文件夹内长按应用也可拉进自定义文件夹。
  - 持久化：SharedPreferences("lalaki_desk") 存 JSON `[{n:名字, a:[组件]}, ...]`，重启不丢。
  - 文件夹格固定插在核心应用之后、其余应用之前。
  - **换签名**：原 /OpencodeTMP/手表DeepSeek/debug.keystore（WatchAI）丢失，
    v35 起改用小智的钥匙 `/AI/手表/小智/keystore/debug.keystore`（WatchXZ）。
    升级需先 `adb uninstall cn.lalaki` 再装，装完重设默认桌面。
- v30（versionCode 30，2.2-watch2col9）：**ANR 修复**——v29 排序 Comparator 里
  `loadLabel()` 每次比较发起一次 PackageManager IPC，n·log n 次 IPC 卡死主线程，
  表现为「桌面偶尔无响应」。修复：排序前预缓存全部 label 到 HashMap，
  排序只做内存比较。**教训：Comparator 里禁止任何 IPC/Binder 调用。**
- v27（versionCode 27）：现代图标绘制 `paintIcon()` 完整版
- v25（versionCode 25，2.2-watch2col4）：新增现代图标绘制 `paintIcon()`
- v24（versionCode 24）：纯黑背景 + nosensor
- v23（versionCode 23）：nosensor 首版
- v22（versionCode 22）：初版 2 列改造

## 构建与安装
```sh
sh build.sh    # 产物 La2col.apk（12.6KB），依赖复用 DeepSeek 项目构建链
adb install -r La2col.apk   # 同签名原地升级，保默认桌面设置
adb shell su -c 'cmd package set-home-activity cn.lalaki/a.a'
```
注意：卸载重装（非 install -r）或系统重置后 preferred 会丢，
按 HOME 弹选择框时需重新 `set-home-activity`。
