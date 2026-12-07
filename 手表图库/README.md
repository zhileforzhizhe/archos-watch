# WatchGallery 手表图库

240×240 方屏手表专用图库（Archos teemo / MTK / Android 7.1），
查看 WearCam 拍摄的照片。替代手机式布局的系统 Gallery。

## 特性
- 扫描 `DCIM/Camera/`（WearCam 拍摄目录），按时间新→旧排序
- **2 列缩略图网格**（120px 方格适配小屏）
- 点击进入全屏：**左右滑动翻页**、单击退出、右上角 `n/m` 计数
- **inSampleSize 解码防 OOM**：缩略图 ~120px、大图 ~720px，
  8MP 原图（3264×2448）绝不整解（整解 = 32MB 内存，本机共 444MB）
- EXIF orientation 旋转修正
- 缩略图 LruCache（maxMemory/8 上限），解码失败单图容错不崩 app
- `nosensor` 锁方向、纯黑背景、运行时权限自检（无权限时引导而非崩溃）

## v1.1（versionCode 2）：修复打开即崩溃

**根因**：`GestureDetector` 在**字段初始化**时用 `this` 作 Context——
Activity 构造期尚未 attach，内部 `getResources()` 抛 NPE，app 一打开就停止运行。
修复：字段只声明，`initDetector()` 移入 `onCreate()` 执行。
（教训：**Activity 字段初始化禁止用 this 作 Context**，所有需要 Context 的
成员初始化一律放 onCreate。）

## 构建
依赖复用 `/OpencodeTMP/手表DeepSeek/dl/` 的 android.jar (API 25) 与 r8.jar，
签名复用 `debug.keystore`（pass android / alias watchai）。

```sh
sh build.sh   # 产物 WatchGallery.apk（约 16.7KB）
```

## 安装（含权限授予）
```sh
adb install WatchGallery.apk
adb shell pm grant com.watch.gallery android.permission.READ_EXTERNAL_STORAGE
```

## 架构
- `GalleryActivity`：网格页（静态 `photos` 数组供 ViewActivity 引用，
  进程内共享免序列化）
- `ViewActivity`：全屏页（GestureDetector onFling 翻页 / onSingleTapConfirmed 退出）
