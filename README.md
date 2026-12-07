# Archos teemo M2 手表全套改造工程

240×240 方屏安卓手表（Archos teemo M2 / MTK / CM14.1 / Android 7.1.1 / 444MB / Magisk root）
的深度"真手表化"改造：自制全套系统应用 + AI 助手。

## 下载

所有 APK 产物**不在仓库里**，统一在 [**Releases**](../../releases) 页下载：
DeepSeek 手表版、小智 AI、桌面、相机、通知、时钟、控制中心、悬浮键、图库，装哪个下哪个。

## 仓库总览

| 目录 | 内容 | 产物（见 Releases） |
|---|---|---|
| `app/` + 根目录 | **DeepSeek 手表版**（本 README 主体）：chat.deepseek.com 私有协议移植，流式聊天+拍照识别+语音输入+侧键连击 | `WatchDeepSeek.apk` |
| `小智/` | **手表小智 AI**：xiaozhi.me 官方服务器语音助手。呼噜守卫（YAMNet 本地检测→云端语音叫醒）、十级敏感度、定时提醒、蜂鸣/震动/语音三种提醒全可调、**葫芦守卫**（屏幕中央 5 连点进离线呼噜守卫，断网可用，只蜂鸣+震动） | `WatchXiaoZhi.apk` |
| `手表桌面/` | 自制桌面（v37）：应用列表、文件夹、排序 | `La2col.apk` |
| `手表相机/` | 相机 | `WearCam.apk` |
| `手表通知/` | 通知中心 | `WatchNotify.apk` |
| `手表时钟/` | 时钟表盘 | `WatchClock.apk` |
| `手表控制中心/` | 快捷开关面板 | `WatchToggles.apk` |
| `手表控制中心原生/` | SystemUI overlay 版控制中心 | `SystemUIWatchOverlay.apk` |
| `手表悬浮键/` | 悬浮快捷键 | `AssistBar.apk` |
| `手表图库/` | 图库 | `WatchGallery.apk` |
| `tools/` | 开发小工具（图标生成、adb 辅助） | — |
| `通宵体检报告-2026-11-10.md` | 系统通宵稳定性测试报告 | — |

## 构建

各应用目录内自带 `build.sh`（javac + d8 + aapt + apksigner，依赖 android.jar / r8.jar）。
小智与桌面共用签名钥匙：`小智/keystore/debug.keystore`（alias `watchxz`，口令 `android`）。

---

# DeepSeek 手表版

240×240 **方屏**安卓手表（Archos teemo / MTK / Android 7.1.1 / armeabi-v7a）上的
DeepSeek 风格 AI 助手：文字聊天（流式回复）+ 拍照识别 + **语音输入
（DeepSeek App 同款，说话变文字）** + **侧键连击快捷按钮** + **本地多会话管理**。
仅官方账号模式（chat.deepseek.com 私有协议完整移植），零外部依赖，
APK 约 200KB（含 opus 软编码库）。

当前版本 **v1.6.1**（versionCode 11）。手表交互按「语音为主入口」设计：
一进应用不弹输入法、麦克风按钮比输入框宽、屏幕连点 3 下进设置、
电源键连击 2/4 下触发快捷功能。

---

## 一、架构（官方账号模式，手表直连公网）

```
手表应用 (com.watch.deepseek)
    │ HTTPS
    ▼
chat.deepseek.com/api/v0
    ├─ users/settings          token 校验
    ├─ chat_session/create     新建会话
    ├─ chat/create_pow_challenge → DeepSeekHashV1 求解（本机 Java 实现，手表上约数秒）
    ├─ chat/completion         流式回复（私有 SSE patch 协议）
    ├─ file/upload_file        拍照识别图片上传（同样带 PoW）
    └─ /api/v0/asr/ws          语音识别 WebSocket（opus 推流，无 PoW）
```

> **历史**：v1.3~v1.4 曾有「自定义接口模式」（wrelay 隧道 + OpenAI 兼容上游），
> v1.5.0 起整体移除（相关遗留文件已从仓库清理，历史可查早期提交），
> 构建与运行均不再使用。

### 如何拿 userToken

手表屏幕小、Android 7.1.1 无法过 reCAPTCHA，短信/密码直接登录不可行
（已实测：`create_sms_verification_code` 返回 `RECAPTCHA_VERIFY_FAILED`）。
通行做法（所有社区 browserless 项目相同）：**在电脑上登录一次，复制 token**：

1. 电脑浏览器打开 `chat.deepseek.com` 并登录
2. F12 → Application（应用）→ Local Storage → `https://chat.deepseek.com`
3. 找到键 `userToken`，复制其 **value**（形如 `x7SYjsIa...`）
   —— 控制台一行搞定：`JSON.parse(localStorage.getItem("userToken")).value`
4. 手表：屏幕连点 3 下进设置 → 登录 → 粘贴 → 保存并验证

token 长期有效（登出/异地才失效）。也可推送到 `/sdcard/watchai.conf`：

```
token=<粘贴 value>
```

> 应用里粘贴整个 localStorage JSON（`{"value":"...","__version":"0"}`）也行，
> 会自动提取 value。网页授权登录（LoginActivity + noVNC 复登工具）见
> 「登录/复登标准流程」一节。

### PoW（DeepSeekHashV1）

`chat/completion` 与 `file/upload_file` 前须先解工作量证明挑战：
算法为 **SHA3-256 变体——Keccak-f[1600] 跳过第 0 轮，只跑第 1..23 轮**；
输入 `salt_<expire_at>_<nonce>`，在 `[0, difficulty)`（默认 144000）内
找 nonce 使哈希等于 challenge；答案 base64(JSON) 放 `x-ds-pow-response` 头。
`Pow.java` 纯 Java 实现，已用 4 组官方 WASM 测试向量验证
（`/OpencodeTMP/手表DeepSeek/powtest/`，主机 x86 全量搜索 144000 约 2 秒，
手表 A53 估计 5~15 秒，期间气泡显示「正在通过安全验证…」）。

## 二、手表 UI 与交互（240×240 方屏）

v1.5.0 起聊天页**无顶栏**、全屏沉浸，用户几乎不打字（语音为主入口）：

- **一进应用不弹输入法**：根布局抢焦点 + Manifest
  `windowSoftInputMode="stateAlwaysHidden|adjustResize"`；
  需要打字时点输入框照常唤出键盘
- **输入行**：窄输入框（84dp，回车即发送）+ **宽麦克风按钮**（占剩余宽度，
  胶囊形，平面矢量图标 `ic_mic` / `ic_stop`，文字「语音」/「停止」；
  录音中红底停止标）
- **三连击进设置**：屏幕上快速连点 3 下（700ms 窗口内，落在消息区）进
  设置页——手表上没有顶栏按钮，这是唯一的常规入口
- **拍照**：输入行「拍照」按钮进相机（含电源键快门，见下节）

**设置页三分类**（左上角「← 退出」返回聊天页）：

| 分类 | 内容 |
|---|---|
| **登录** | userToken 粘贴/验证、网页授权登录、退出登录、watchai.conf 说明 |
| **快捷按钮** | 侧键连击 2 下 / 4 下的功能配置（三选一循环，见下节） |
| **会话管理** | 新建会话、会话列表（● 当前标记）、点击切换、「删」移除 |

## 三、快捷按钮（侧键电源键连击）

手表熄屏时按电源键会产生 `SCREEN_OFF` / `SCREEN_ON` 交替广播：
**每按一下 = 1 个事件**。`QuickButtonService` 常驻监听并计数：

- 停止连击后静默 **1200ms** 判定：**2 个事件 = 连击 2 下，4 个 = 连击 4 下**
- **奇数忽略**（屏幕停在反状态 = 误触或半途而废；连击结束态为灭屏，
  服务用 `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` 唤屏再触发）
- 每档功能三选一循环：**拍照 → 语音输入 → 打开设置**
  （设置页点该行循环切换；默认 2 下=拍照、4 下=语音输入；
  旧版本遗留配置值自动回退默认）
- **相机存活跳过**：`CameraActivity.isAlive()`（静态存活标志，非 resumed）
  为真时拍照档不触发——电源键归相机的抢拍逻辑管
- `BootReceiver` 开机自启服务；ChatActivity 启动时也会拉起一次兜底

触发 voice/settings 时 Intent 须加 `FLAG_ACTIVITY_CLEAR_TOP`：
ChatActivity 是 singleTask 根 activity，若相机/设置压在其上，
不加则只把任务带前台、`onNewIntent` 收不到（实测踩坑）。

## 四、本地多会话（会话管理）

对标 DeepSeek App 左侧会话栏的**切换 / 新建 / 删除**，全部本地实现
（不做服务器同步），入口在设置第三分类：

- 存储：SharedPreferences `watchai_sessions`
  - `slist` = 逗号分隔会话 id 列表（新在前）
  - `s_<id>` = JSON `{"t":标题, "ws":官方wsid, "wp":wparent, "m":[{"r":角色,"x":文本}...]}`
  - `cur` = 当前会话 id
- 标题 = 首条用户消息前 12 字（只在首次生成）
- 每条用户消息发出、每条回复完成即落盘；切换/删除前当前会话先落盘
- 官方 wsid/wparent 随会话一起保存恢复，各会话在官方服务器侧互不串线
- **照片不持久化**（仅内存保留最近一张，防 SharedPreferences 膨胀）
- `sessionVersion` 静态版本号：切换/新建/删除时 +1，
  ChatActivity `onResume` 检测到变化即重建消息视图
- **busy（等待回复中）禁止切换/新建/删除**，防串会话
- 删除当前会话时自动切到最新剩余会话（没有则就地新建空会话）

## 五、电源键快门（拍照界面）

Android 7.1.1 的电源键通常被系统拦截不下发给应用，因此**双层方案**：

1. **keycode 拦截**：若 MTK 固件把 `KEYCODE_POWER / WAKEUP / CAMERA / FOCUS`
   下发给前台应用，`dispatchKeyEvent` 直接当快门（按键全打日志 `WatchDS`）
2. **SCREEN_OFF 兜底**：按电源键关屏的瞬间（`ACTION_SCREEN_OFF` 广播），
   抢在释放相机前直接 `takePicture`；再按一次电源键亮屏即见照片确认页

两种路径由捕获标志互斥，不会重复拍。**实测方法**：手表进拍照界面后按侧键，
主机跑 `adb logcat -s WatchDS` 观察日志：
- 出现 `CameraActivity key: code=26` → 层①生效（屏幕未变黑，直接出确认页）
- 出现 `SCREEN_OFF in camera` → 层②生效（黑屏拍照，亮屏见确认页）
- 两者都无 → 固件完全拦截，只能用屏幕快门按钮（届时再议）

## 六、部署（一次性）

前提：手表已开机、WiFi 已连、ADB 调试开启（`192.168.162.36:5555`）。

```sh
adb connect 192.168.162.36:5555          # 手表上线后
adb install -r WatchDeepSeek.apk
adb shell pm grant com.watch.deepseek android.permission.CAMERA
adb shell pm grant com.watch.deepseek android.permission.RECORD_AUDIO
adb shell pm grant com.watch.deepseek android.permission.READ_EXTERNAL_STORAGE

# 可选：token 推送到 /sdcard/watchai.conf（应用首次启动自动读取）
# token=<userToken value>
```

## 七、日常恢复（手表重新上电后）

手表每次断电重启后 WiFi 与 adb 都会掉，恢复步骤：

1. 手表开机、连上 WiFi（同一局域网）、确认 ADB 调试开启
2. 主机：`adb connect 192.168.162.36:5555`
3. 手表上打开 DeepSeek 应用（`BootReceiver` 已自动拉起快捷按钮服务）

注意：**手表息屏后 WiFi 会休眠**；手表亮屏后数秒内自动恢复。
如需手表长时间不离线，可在手表 adb 连上后执行
`adb shell svc power stayon true`（保持常亮，代价是耗电）。
手表屏幕超时被设为 9999999ms（约 2.8 小时），过夜仍会灭屏，
测试前先 `adb shell input keyevent 26` 唤醒。

## 八、配置说明

`/sdcard/watchai.conf`（`#` 开头为注释），现仅一个有效键：

| 键 | 含义 |
|---|---|
| `token` | 官方模式 userToken（浏览器 localStorage 的 value） |

（v1.5.0 起 `mode` / `key` / `base_url` / `model` / `vmodel` 等
自定义接口模式的键已废弃，读到也忽略。）

## 九、构建 APK

依赖：OpenJDK、aapt / zipalign / apksigner（Debian 包），
android.jar (API 25) 与 r8.jar 见 `build.sh` 内路径（放在
`/OpencodeTMP/手表DeepSeek/dl/`）。

```sh
sh build.sh          # 产出 WatchDeepSeek.apk
```

构建链共 7 步（v1.6.0 起因代码引用 vector drawable 需生成 R.java，
新增第 1 步 aapt）：

```
aapt 生成 R.java → javac → d8 → aapt 打包资源
→ 加入 classes.dex + native lib → zipalign → apksigner
```

PoW 回归（4 组官方 WASM 测试向量 + solve 回归 + 性能基准）：

```sh
cd /OpencodeTMP/手表DeepSeek/powtest
cp /AI/手表/app/src/com/watch/deepseek/Pow.java com/watch/deepseek/
javac com/watch/deepseek/Pow.java com/watch/deepseek/PowTest.java -d out
java -cp out com.watch.deepseek.PowTest
```

## 十、故障排查

| 现象 | 处置 |
|---|---|
| 官方模式回复前等几秒 | 正常：PoW 安全验证在手表本机计算（约 5~15 秒），气泡会显示「正在通过安全验证…」 |
| 提示登录已失效 | token 过期：重新从浏览器复制 userToken 粘贴（设置 → 登录），或走「登录/复登标准流程」 |
| 图片识别失败 | 看 logcat `WatchDS`；上传协议若被官方调整，需对照社区逆向项目更新 `DeepSeekWeb.java` |
| 点麦克风提示「语音组件加载失败」 | so 未加载成功：看 logcat `OpusEncoder`（常见为 dlopen 符号错误）；确认 APK 内有 `lib/armeabi-v7a/libopusjni.so` 且带 `DT_NEEDED libc.so/libm.so` |
| 语音识别失败 / 未识别到内容 | 看 logcat `VoiceInput`（含 end 错误码：4=音频格式、10=无声）；环境太吵或麦克风被挡；识别走官方服务器，需手表 WiFi 在线 |
| 点麦克风提示需登录 | 语音仅官方模式可用；token 过期到设置页重新投递（见「登录/复登标准流程」） |
| 语音填入的文字不对 | 识别结果就是服务器返回；说话离麦克风近一点、语速放慢重试 |
| 拍照的字仍是反的 | `CameraActivity.process()` 里 `m.postScale(-1, 1)` 方向不对，改成 `(1,-1)` 或删除（视实测定） |
| 相机内电源键拍照无反应 | 进拍照界面后主机 `adb logcat -s WatchDS`，按侧键看日志输出，按「电源键快门」一节的结论对照 |
| 三连击进不了设置 | 3 次点按须在 700ms 窗口内且落在消息区；看 logcat `WatchDS` 的 `tripleTap count=` 日志确认计数 |
| 侧键连击不触发 | 熄屏状态连按电源键 2/4 下，停手等约 1 秒；看 logcat `WatchDS` 的 `quick button trigger`；相机开着时拍照档会主动跳过（`quick camera skip`） |
| 连击偶数却没触发 | 奇数次数被有意忽略（屏幕停在反状态）；确保结束时屏幕为灭屏状态 |
| 切换会话后消息没变 | ChatActivity 需经 onResume 重建；从设置返回聊天页即触发；仍异常看 `sessionVersion` 逻辑 |
| 会话切换/删除被拒 | 回复进行中（busy）禁止操作，等回复完成再试 |

### adb 自动化实测坑（MTK 手表，重要）

- `input tap` 每次要 1~2 秒（JVM 启动），**测不了三连击时序**——
  需 3 个并行 `adb shell input tap`、间隔 `sleep 0.35`
- `sendevent` 在此固件上是死的（write 成功但 evdev 不分发，getevent 收不到）
- `SCREEN_OFF/ON` 是受保护广播，shell 发不了（快捷按钮只能真人按电源键测）
- SettingsActivity / CameraActivity 非 exported，`am start` 被
  SecurityException 拒（设置只能三连击进）
- logcat 缓冲区小，亮灭屏刷屏会冲掉旧日志
- 屏幕最底部约 17px 触摸带是死的（按钮贴底边点不动，需滚动露出）
- 软键盘弹出后盖住下半屏；`input text` 会被中文输入法当拼音转换

## 十一、文件清单

| 路径 | 说明 |
|---|---|
| `WatchDeepSeek.apk` | v1.7 安装包（versionCode 12） |
| `app/` | 应用源码（12 个 Java 文件 + 清单 + 图标 + opus 库） |
| `app/src/.../ChatActivity.java` | 聊天页（无顶栏、三连击进设置、宽麦克风、会话重建、auto_voice） |
| `app/src/.../SettingsActivity.java` | 设置页三分类（登录 / 快捷按钮 / 会话管理） |
| `app/src/.../ChatStore.java` | 全局状态 + 配置存取 + 本地多会话持久化 + 快捷按钮枚举 |
| `app/src/.../QuickButtonService.java` | 侧键连击监听服务（SCREEN_OFF/ON 计数 + 1200ms 静默判定） |
| `app/src/.../BootReceiver.java` | 开机自启快捷按钮服务 |
| `app/src/.../CameraActivity.java` | 相机（isAlive 静态存活标志、电源键快门双层方案） |
| `app/src/.../LoginActivity.java` | 网页授权登录（8718 端口接收 token） |
| `app/src/.../DeepSeekWeb.java` | 官方模式：chat.deepseek.com 私有协议客户端 |
| `app/src/.../AsrClient.java` | 语音输入：ASR WebSocket 客户端（纯 Java RFC6455） |
| `app/src/.../VoiceInput.java` | 语音输入：录音 → opus 编码 → WS 推流管理器 |
| `app/src/.../OpusEncoder.java` | 语音输入：libopus JNI 包装 |
| `app/src/.../Pow.java` | DeepSeekHashV1（Keccak 23 轮）纯 Java 实现 |
| `app/src/.../Api.java` | 回调接口 + 纯转发（历史遗留薄层） |
| `app/res/drawable/ic_mic.xml` / `ic_stop.xml` | 麦克风/停止平面矢量图标（v1.6.0） |
| `app/libs/armeabi-v7a/libopusjni.so` | libopus 1.5.2 定点版（armeabi-v7a 交叉编译）+ JNI 桥 |
| `build.sh` | 手工构建链 7 步（aapt 生成 R.java → javac → d8 → aapt → zip → align → sign） |
| `relay/wrelay.c` / `relay/wrelay` | 【已废弃】自定义模式手表端中继（v1.5.0 移除，存档） |
| `tools/host_relay.py` / `start_tunnel.sh` | 【已废弃】自定义模式隧道驱动 / 一键启动（存档） |
| `tools/test_relay_local.py` | 【已废弃】本地全链路协议自测（存档） |
| `tools/mock_server.py` / `make_icon.py` | 模拟服务器（早期链路排障用）/ 图标生成 |
| `tools/adb_reverse.py` | 【已废弃】raw-socket reverse 脚本（adbd bug 留档） |

### 移植版协议调研档案

官方模式协议细节来自社区逆向（2026-11 实测校准）：

- 端点实测：`create_sms_verification_code` 需 reCAPTCHA（故用 token 方式登录）；
  `login_by_mobile_sms` 存在但缺防护头；`create_pow_challenge` 需登录
- 响应包络：HTTP 200 + `{code, msg, data:{biz_code, biz_msg, biz_data}}`；
  错误码 40002=缺 token、40300=缺头、40301=PoW 无效
- SSE 为私有 patch 协议（`{p, o, v}` 路径增量 + fragments），参照
  l-spaces/deepseek-api 语料文档实现；正文 chunk 空格必须保留
- 请求头基线：`x-client-version: 2.0.3`（2026-04-29 起）、`x-client-platform: web`
- ASR：`wss://chat.deepseek.com/api/v0/asr/ws?preferred_language=auto&format=opus`
  （唯一可用格式，pcm 路径坏的）；end 错误码 0 成功 / 4 invalid_input / 10 no_audio

## 十二、官方登录/复登标准流程（token 过期后照此重跑）

```sh
# 1. 容器里起 noVNC 远程浏览器（用户手机浏览器亲手过滑块）
node /OpencodeTMP/手表DeepSeek/login-tool/vnc-login.mjs
#    → 用户打开 http://<容器IP>:6080/，滑数美滑块、输短信码、登录
#    → 脚本轮询 localStorage.userToken，抓到后自动投递手表并清理
# 2. 若自动投递失败，手动补投（token 已存 token.txt）：
adb connect 192.168.162.36:5555
adb shell "input keyevent KEYCODE_WAKEUP; am start -n com.watch.deepseek/.LoginActivity"
TOKEN=$(cat /OpencodeTMP/手表DeepSeek/login-tool/token.txt)
curl -G 'http://192.168.162.36:8718/t' --data-urlencode "k=$TOKEN"
#    → 手表授权页常驻显示「✓ 官方账号登录成功」即成功
```

## 十三、变更记录

### v1.7（2026-11-10，versionCode 12）

**拍照后选问法**（本轮核心需求："拍完照让我选用第几个问法，而不是直接配默认文字发送"）：

- **拍照返回主界面后弹全屏选择层**：缩略图 + 2×2 预设问法按钮 + 底部「自定义…/取消」
  - 选预设 → 以所选问法作为消息文本直接发送（带图）
  - 「自定义…」→ 关闭选择层、照片保留，用户自行输入问题后点发送
  - 「取消」→ 丢弃照片
  - 选择层显示期间屏蔽消息区三连击（防误进设置）
- **预设问法可自定义**：默认 4 条「这是什么？/ 识别图中的文字 / 描述图片内容 /
  有什么用处？」；设置页新增「拍照提问词」编辑区（4 个字段 + 保存）
- 未配置任何问法时保持旧行为（默认视觉提示词直发）
- 实测通过：拍照 → 确认 → 识别 → 选择层 → 点「这是什么？」→ 带图发送 → 收到回复

### v1.6.1（2026-11-10，versionCode 11）

摄像头清晰度修复（本轮核心）——查明传感器实为 **800 万像素（3264×2448）**，
此前清晰度差是软件没用满：

- **拍照分辨率**：1600×1200 目标 → `maxSize()` 直接取传感器最大（3264×2448）
- **JPEG 质量**：拍摄 90 → 95
- **识别图分辨率**：`process()` 采样目标 640 → **1280**（文字识别清晰度翻倍，
  内存峰值 ~16MB 可承受）
- **识别图压缩**：82 → 90
- 新增 `maxSize()` 辅助方法；实测 8MP 拍摄 + 4:2:2 色度采样验证通过

### v1.6.0（2026-11-10，versionCode 10）

对齐「语音为主入口」的使用习惯（用户对着手表语音提的需求）：

- **一进应用不弹输入法**：根布局抢焦点 +
  `windowSoftInputMode="stateAlwaysHidden|adjustResize"`；点输入框仍可打字
- **麦克风按钮加宽**：输入框缩窄至 84dp，麦克风占满剩余宽度（胶囊按钮）
- **麦克风图标平面化**：vector drawable `ic_mic` / `ic_stop` 替换 🎤 立体 emoji
- **设置三分类**：登录 / 快捷按钮 / 会话管理
- **快捷按钮精简**：去掉 6 下档，只留 2 下和 4 下；每档三选一循环
  （拍照 → 语音输入 → 打开设置）；旧配置值自动回退默认
- **本地多会话**（见第四节）：切换 / 新建 / 删除，自动落盘，
  `sessionVersion` 驱动聊天页重建，busy 时禁止切换

构建链同步升级为 7 步（新增 aapt 生成 R.java，vector drawable 需代码引用）。

### v1.5.0（2026-11-10，versionCode 9）

手表形态交互大改版：

- **聊天页去顶栏**：全屏沉浸，无标题栏
- **三连击进设置**：消息区 700ms 内连点 3 下（`dispatchTouchEvent` 统计
  ACTION_DOWN），替代顶栏入口
- **设置页左上角「← 退出」**
- **砍掉自定义接口模式**：wrelay 隧道、zysher 配置全部移除，仅官方账号模式
- **快捷按钮**（QuickButtonService）：熄屏连按电源键 2/4/6 下触发动作；
  `BootReceiver` 开机自启；双击电源键全局拍照（相机存活时跳过，
  `CameraActivity.isAlive()` 静态标志）；触发 ChatActivity 须
  `FLAG_ACTIVITY_CLEAR_TOP`（singleTask 踩坑）

### v1.4.0（2026-11-09，versionCode 8，语音输入移植）

**DeepSeek 手机 App 的「按住说话→变文字」功能完整移植到手表**（用户实测通过）。
聊天页输入框右侧新增 🎤 按钮：点一下开始录音（按钮变红），再点一下结束并识别，
文字自动填入输入框。仅官方模式可用（复用 userToken 鉴权）。

#### 逆向过程（DeepSeek App 2.7.5 → 手表可用）

1. **语音后端定位**：App 的语音不是端侧识别，也不是讯飞/腾讯 SDK 直连——
   App smali（`ji.smali` 构建 URL、`e20/ga0/ha0` 录音发送链）逆向出
   **DeepSeek 自家后端就有 ASR WebSocket 端点**：

   ```
   wss://chat.deepseek.com/api/v0/asr/ws?preferred_language=auto&format=opus|pcm
   ```

   握手仅需标准 web 头 + `Authorization: Bearer <userToken>`，**无 PoW**。
   腾讯云 AITranscriber 在 DeepSeek 服务器后面，密钥不下发——意味着用手表
   已有的 token 就能调用，功能可移植。

2. **消息协议（实弹探测 + smali 交叉确认）**：

   | 方向 | 消息 | 说明 |
   |---|---|---|
   | 服务器→客户端 | `{"type":"start","audio_id":"<uuid>"}` | 连接后立即下发 |
   | 客户端→服务器 | 二进制帧 = 原始 opus 包 | 无封装，20ms/包 |
   | 客户端→服务器 | `{"type":"finish","finish_reason":"done"}` | 结束并识别 |
   | 客户端→服务器 | `{"type":"finish","finish_reason":"cancel"}` | 取消 |
   | 服务器→客户端 | `{"type":"ack","client_event":"done"}` | 确认收到 finish |
   | 服务器→客户端 | `{"type":"result","result":"文字"}` | 识别结果 |
   | 服务器→客户端 | `{"type":"end","code":N,"msg":"...","toast":"..."}` | 结束码 |

   end 错误码实测：`0` 成功、`4` invalid_input（音频格式非法）、
   `10` no_audio（没发音频就 finish）。

3. **音频格式攻坚**：服务器 `format=pcm` 路径**实测是坏的**——
   16k/8k/24k/32k/44.1k/48k 采样率 × 小端/大端/WAV/float32/mulaw 共 10 种
   PCM 变体全部 `code:4 invalid_input`。**唯一可用格式 = opus**
   （ffmpeg libopus 生成、Ogg 解包取原始包、逐包 20ms 发送 → 识别一字不差）。

4. **手表无 opus 编码器**：MTK 平台 `media_codecs.xml` 音频编码器只有
   Vorbis/ADPCM（连 AAC 都没有），且手机 App 硬编码路径要求 API 29+
   MediaCodec opus encoder。解决方案：**容器内交叉编译 libopus 1.5.2
   定点版**（`--enable-fixed-point`，定点比浮点在 armv7 更快且不依赖软浮点）：

   ```sh
   # 源码：Debian pool（GitHub/xiph 被墙）
   curl -LO https://deb.debian.org/debian/pool/main/o/opus/opus_1.5.2.orig.tar.gz
   ./configure --host=arm-linux-gnueabihf --disable-shared --enable-static \
     --disable-doc --disable-extra-programs --enable-fixed-point \
     CC=arm-linux-gnueabihf-gcc \
     CFLAGS="-Os -mthumb -march=armv7-a -mfpu=neon -mfloat-abi=hard -fno-stack-protector"
   make -j4
   # JNI 桥：-nostdlib -static-libgcc（不链 glibc；glibc/bionic 共有的
   # memcpy/malloc/__aeabi_* 留 undefined 由 bionic 运行时解析；
   # glibc 特有符号 stderr/__fprintf_chk 用 bcompat.c stub 兜底）
   arm-linux-gnueabihf-gcc -shared -fPIC -nostdlib -static-libgcc \
     -I opus-1.5.2/include -I jniinc -I $JDK/include \
     opus_jni.c bcompat.c opus-1.5.2/.libs/libopus.a -o libopusjni.so
   # 关键一步：Android linker 只从 DT_NEEDED 闭包解析符号，
   # 空依赖时报 "cannot locate symbol \"log\""——必须补 bionic 依赖：
   patchelf --add-needed libc.so --add-needed libm.so libopusjni.so
   ```

   产物 193KB，仅依赖 bionic libc.so/libm.so。完整构建树在
   `/OpencodeTMP/手表DeepSeek/opusbuild/`（含 jniinc/jni_md.h——32 位 ARM
   必须自定义为 `jlong=long long`，aarch64 JDK 头文件直接用会错 ABI）。

5. **手表端实现**：
   - `AsrClient.java`：纯 Java RFC6455 客户端（SSLSocket 手写 HTTP Upgrade
     握手 + 帧编解码，API 25 无现成 WS 库）
   - `VoiceInput.java`：AudioRecord 16k/mono/16bit 录音 → 每凑 20ms（320
     samples）软编码 opus（complexity 4、32kbps voip）→ WS 二进制帧实时推流；
     60 秒自动截断；取消发 `finish/cancel`
   - 权限：`RECORD_AUDIO`（首次点麦克风弹系统授权）

#### 复用说明

- 语音功能用与聊天相同的 userToken，token 过期语音会提示重登（设置页重新投递）
- `format=pcm` 若日后官方修复，可去掉 so 直发 PCM 省内存——目前必须 opus

### v1.3.1 / v1.3.2（2026-11-09，实战首登修复）

**首次真实登录实战（noVNC 远程浏览器方案）暴露并修复了三个问题：**

1. **LoginActivity 请求行解析 bug（v1.3.1 修复）**
   `"GET /t?k=xxx HTTP/1.1"` 取第一个空格后子串时把 `" HTTP/1.1"`
   一起带进了 token，导致手表保存脏 token、验证必失败。
   现在先在第二个空格处截断再取 query；`param()` 返回值 trim 防御。
2. **LoginActivity 未导出（v1.3.2 修复）**：`android:exported="true"`，
   现在 `adb shell am start -n com.watch.deepseek/.LoginActivity` 可直接
   拉起授权页——token 投递全链路可脚本化，无需手表上手动操作。
3. **adb 自动化实测坑（MTK 手表）**：见「故障排查」一节末尾。

**协议补充情报（实测 chat.deepseek.com 2026-11）：**
- 短信登录端点 `POST /api/v0/users/create_sms_verification_code`，
  正确字段 `mobile_number`（不是 mobile）+ `scenario:"login"`（不是 normal），
  强制要数美验证：`shumei_verification={region,rid}`（数美 org
  `P9usCUBauxft8eAmUXaZ`，SDK castatic.fengkongcloud.cn/pr/v1.0.4/smcp.min.js）
- 密码登录端点在 AWS WAF JS 挑战后面（202 挑战页可被真浏览器自动通过）
- 登录页主 JS：fe-static.deepseek.com（静态 CDN，不在 WAF 后）
- 官方 API 的 userToken（SMS 登录后）为 64 位 base64 变体字符串
  （含 `+/`），URL 传输必须 encode（`curl -G --data-urlencode`）

### v1.3 / v1.3.0（2026-11-09）

- **方屏适配**：布局按 240×240 方屏重排（此前误按圆屏做的保守安全区已放宽）
- **电源键快门**：拍照界面按侧边电源键即拍（双层方案，见第五节）
- **双模式**：官方账号版（chat.deepseek.com 移植，含 PoW/会话/图片上传/流式）
  + 自定义 OpenAI 接口版（v1.5.0 已移除）
- **PoW**：DeepSeekHashV1 纯 Java 实现并过官方测试向量
- watchai.conf 支持 `mode` / `token`；清空对话时官方会话一并重置
