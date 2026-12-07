# SystemUI 方屏适配（直改 SystemUI.apk 本体）

> 2026-11-10 完成并已部署上表，含整机重启验证。
> 本方案取代已否决的 RRO overlay 路线（overlay 开机扫描导致卡开机，见《手表抢救-USB修复指南.md》）。

## 效果（240×240 方屏，密度 150，1dp=0.9375px）

| 资源 | 改前 | 改后 | 实测 |
|---|---|---|---|
| `status_bar_header_height` | 104dip (98px) | **64dip** | header 高 63px |
| `qs_tile_height` | 88dip (83px) | **56dip** | 磁贴高 53px |
| `qs_tile_margin` | 16dip | **4dip** | 两行磁贴全上屏 |
| `qs_tile_margin_top` | 16dip | **4dip** | （land 2dip 变体保留） |
| `quick_settings_num_columns` | 3（第4块被截断） | **2** | 4 磁贴 2×2 完整显示 |

磁贴布局实测（uiautomator）：亮度条 y81–126（48dip 布局字面量，未动）；WLAN/蓝牙 y130–183，勿扰/电池 y187–240，恰好铺满屏底。
顶部下滑手势、通知面板均保持原生行为，未做任何手势劫持。

## 方法：二进制直改 resources.arsc

github 不通拿不到 apktool，且 5 个值的位置与编码全部已知，故直接改资源表二进制：

1. 解析 arsc 的 `ResTable_type` chunk，按 (typeId, entryIdx) **精确定位**资源 entry
   （值有大量重复如 0x1001，裸搜字节会误伤 `qs_panel_padding` 等同值资源）
2. 校验旧值后改写 data 字段，按 config 变体分别处理：
   - `qs_tile_margin_top` 的 land=2dip 变体保留，只改 16dip 变体
   - `quick_settings_num_columns` 的 land/w550dp=4 变体保留，只改值为 3 的变体
3. 重建 zip（resources.arsc 保持 **Stored**，剔除旧 META-INF 签名）
4. `zipalign 4` → `apksigner sign --key platform.pk8 --cert platform.x509.pem`
   （platform 测试密钥与原 SystemUI 签名一致，MD5 `8ddb342f2da5408402d7568af21e29f9`）

进程级验证即可：替换 apk 后 `kill $(pidof com.android.systemui)` 由 AMS 自动拉起新版，
**无需整机重启探路**（本次仍做了重启终验，通过）。

## 文件

| 文件 | 说明 |
|---|---|
| `/OpencodeTMP/手表SystemUI/patch_arsc.py` | 补丁脚本（含 entry 解析与防误伤校验） |
| `/OpencodeTMP/手表SystemUI/SystemUI-watch.apk` | 成品（md5 `d61f11e44f92068221e8193a07d1c962`） |
| `/OpencodeTMP/手表SystemUI/SystemUI-orig.apk` | 原始备份（md5 `72a981ba7689b34bb7fd1c9017d31027`） |
| `/OpencodeTMP/手表SystemUI/keys/platform.pk8 + .pem` | AOSP 平台测试密钥 |
| 手表 `/data/local/tmp/SystemUI-orig-ondevice.apk` | 手表本机应急回滚副本（不依赖网络/电脑） |

## 回滚

```sh
adb connect <手表IP>:5555
adb push SystemUI-orig.apk /data/local/tmp/rollback.apk
adb shell su -c 'mount -o remount,rw /system && \
  cp /data/local/tmp/rollback.apk /system/priv-app/SystemUI/SystemUI.apk && \
  chmod 644 /system/priv-app/SystemUI/SystemUI.apk && \
  kill $(pidof com.android.systemui)'
# SystemUI 重启后即恢复原版
```

手表已断网/电脑不可用时，任意 adb shell 可直接用机内副本：
`cp /data/local/tmp/SystemUI-orig-ondevice.apk /system/priv-app/SystemUI/SystemUI.apk`

## 已知限制

- 亮度条高度 45px（48dip）是 QSFramerate 布局代码字面量，资源表改不了，保留
- header 实测 63px（目标 60px），多出 3px 来自内部内容最小高度撑出，无碍
- 磁贴第 5、6 个（长按可加的）在 2 列布局下顺延到第二屏，属预期
