# SystemUI 原生控制中心适配方屏（RRO 覆盖）

**目标**：不重做、不劫持手势——把 **原生 SystemUI 下拉面板**（顶部下滑呼出）适配
Archos teemo 240x240 方屏。手表没有手电筒，flashlight 磁贴已从 `sysui_qs_tiles` 移除。

## 改动内容（overlay 只覆盖 5 个资源，无代码、无布局覆盖，最坏情况只是尺寸不合适）

| 资源 | 原值 | 覆盖值 | 效果 |
|---|---|---|---|
| `dimen/status_bar_header_height` | 104dp (98px) | 64dp (60px) | 压头部，通知区多 38px |
| `dimen/qs_tile_height` | 88dp (83px) | 56dp (52.5px) | 磁贴变矮 |
| `dimen/qs_tile_margin` | 16dp (15px) | 4dp (3.75px) | 行距收紧 |
| `dimen/qs_tile_margin_top` | 16dp (15px) | 4dp (3.75px) | 顶部间距收紧 |
| `integer/quick_settings_num_columns` | 3 | 2 | 4 磁贴排 2x2 整屏网格 |

效果：磁贴区 y=126 起（亮度条 48dp 是布局字面量改不了），两行磁贴
129.75~238.5px **全部进屏**（原先第二行磁贴 y=239 起、在 240px 屏幕外根本看不见）。

## 文件

- `overlay/AndroidManifest.xml` —— `<overlay android:targetPackage="com.android.systemui"/>`
  （N7.1 的 framework-res 没有 `isStatic` 属性，放 /vendor/overlay 即按静态 overlay 处理）
- `overlay/res/values/dimens.xml`、`integers.xml` —— 覆盖值
- `build.sh` —— 构建：aapt `-I framework-res.apk`（内部 attr 需要）+ zipalign + **platform 测试密钥签名**
- 产物 `SystemUIWatchOverlay.apk`

## 为什么必须用 platform 测试密钥签名

手表 SystemUI 用 AOSP 公版平台**测试证书**（MD5 `8ddb342f2da5408402d7568af21e29f9`）。
Nougat 起 PMS 开机扫描 `/vendor/overlay` 时**校验 overlay 与 target 同签名**，
debug key 签的会被直接忽略——这正是 Layers 主题死于 Android 7 的原因。
platform 测试密钥是 AOSP 公开的（build 仓库 `target/product/security/`），
密钥已在 `/OpencodeTMP/手表SystemUI/keys/`。

## 部署（已部署部分）

```sh
# 1. 放进 /vendor/overlay（/vendor 是 /system/vendor 符号链接）
adb push SystemUIWatchOverlay.apk /data/local/tmp/
adb shell su -c 'mount -o remount,rw /system'
adb shell su -c 'mkdir -p /system/vendor/overlay'
adb shell su -c 'cp /data/local/tmp/SystemUIWatchOverlay.apk /system/vendor/overlay/'
adb shell su -c 'chmod 644 /system/vendor/overlay/SystemUIWatchOverlay.apk'

# 2. 生成 idmap（root 可绕过签名校验手工生成，但仅重启 SystemUI 不生效——
#    overlay 路径要 PMS 开机扫描时写进 SystemUI 的 ApplicationInfo 才会被加载）
adb shell su -c 'idmap --scan com.android.systemui \
    /system/priv-app/SystemUI/SystemUI.apk /data/resource-cache /system/vendor/overlay'
adb shell su -c 'chown system:system /data/resource-cache/*'

# 3. 重启手表（开机 PMS 扫描 → 校验签名 → 应用）
```

## 回退

```sh
adb shell su -c 'mount -o remount,rw /system'
adb shell su -c 'rm /system/vendor/overlay/SystemUIWatchOverlay.apk'
adb shell su -c 'rm /data/resource-cache/system@vendor@overlay@SystemUIWatchOverlay.apk@idmap'
adb shell su -c 'rm /data/resource-cache/overlays.list'
# 重启手表即完全恢复原生
```

## 已验证（2026-11-10）

- 手动 idmap + 重启 SystemUI：idmap 生成成功、SystemUI 稳定无 crash、面板正常
- 仅重启 SystemUI **不够**：overlay 加载链是 PMS 开机扫描 → SystemUI 进程重建时
  经 ApplicationInfo 取 overlay 路径，进程级重启拿不到新 overlay 注册
- 待整机重启验证最终效果（电量充足时执行）
