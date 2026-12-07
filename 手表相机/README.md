# WearCam 手表相机

240×240 方屏手表专用相机（Archos teemo / MTK / Android 7.1）。
替代移植包预装的英文相机 Camu（已卸载）。

## v1.1（versionCode 2）：畸变修复 + 预览清晰度提升

- **畸变根因**：`openCamera()` 启动预览后**漏调 `layoutPreview()`**——
  center-crop 比例修正逻辑一直存在但首次打开从未执行，
  4:3 预览被拉伸填满 240×240 方屏（纵向拉长）。
  修复：`startPreview()` 后立即调用 `layoutPreview()`。
  （DeepSeek app 内相机无畸变，正是因为它的预览布局走了正确的比例修正路径。）
- **预览分辨率 800×480 → 1280×720**：取景画面明显更细腻。
  注意区分：**拍照出图一直是 8MP（3264×2448）清晰的**，
  此前「看着糊」是取景预览分辨率低，不是拍照不清晰。

## 特性
- **8MP 满分辨率拍照**（3264×2448 + JPEG 100）：本机传感器实为 800 万像素，
  系统原相机只用了 200 万，本相机把清晰度用满
- **预览 center-crop 无畸变**：4:3 传感器画面按比例裁切填方屏，无拉伸
- **中文界面**、`nosensor` 锁定方向（本机加速度计轴向与面板不一致，
  跟随传感器的界面会转错方向）
- 大快门按钮（78px）适配小屏，支持前后切换（单摄时自动隐藏）
- 左上角实时显示当前拍照分辨率
- 自动对焦（continuous-picture 优先，定焦模组自动降级直拍）
- 照片存 `DCIM/Camera/`，自动进媒体库
- 注册 `IMAGE_CAPTURE`，可被第三方 app 作为系统相机调用

## 构建
依赖复用 `/OpencodeTMP/手表DeepSeek/dl/` 的 android.jar (API 25) 与 r8.jar，
签名复用 `debug.keystore`（pass android / alias watchai）。

```sh
sh build.sh   # 产物 WearCam.apk（约 16KB）
```

## 安装（含权限授予）
```sh
adb install WearCam.apk
adb shell pm grant com.watch.wearcam android.permission.CAMERA
adb shell pm grant com.watch.wearcam android.permission.WRITE_EXTERNAL_STORAGE
```
