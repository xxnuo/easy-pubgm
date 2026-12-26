# Easy PUBG Mobile

和平精英全自动掉分工具，单局实测约 3.5 ~ 4 分钟（含出生岛倒计时）。

![preview](./assets/preview.jpg)

项目提供**两套完全独立、可单独使用**的方案，共享同一套自动挂机决策逻辑，仅运行环境与权限要求不同：

- **方案一：AutoEasyPubgm 原生后台挂机 App（推荐）**（[autoeasypubgm/](autoeasypubgm/)）：独立 Android App，**不依赖 AutoJS6 及任何外部插件**，内置离线 PP-OCRv6 与纯 Kotlin 视觉/航线引擎，支持 Shizuku（免 Root）与 Root 在后台虚拟副屏静默挂机，支持切换「常规掉分」与「小黑屋刷时长」双模式。
- **方案二：AutoJS6 前台挂机脚本（免 Shizuku / 免 Root）**：独立 AutoJS6 脚本，无需 Root 也无需 Shizuku，适合仅安装 AutoJS6 在前台直接运行：
  - [easypubgm.js](easypubgm.js)：常规掉分脚本（海岛智能入海速沉）。
  - [easypubgm_blackroom.js](easypubgm_blackroom.js)：小黑屋刷时长脚本（陆地中段跳伞 + 局内持续活跃移动/随机转向/跳跃翻越/防溺水上岸）。

## 方案一：AutoEasyPubgm 原生后台挂机 App（推荐）

### 核心特性

- **独立免 AutoJS6**：内置离线 RapidOCR (`PP-OCRv6`) 与纯 Kotlin CV/航线规划引擎，底层通过 JNI (`ae_native.c`) 与系统 Binder 反射执行，无需安装 AutoJS6、OpenCV 或任何外部 OCR 插件。
- **双特权后端与多模式安全触控**：默认 `auto` 模式优先使用 Shizuku（UID 2000，免 Root），不可用时自动回退 Root（UID 0），也可在设置页手动切换。触控支持「自动 / 内核 `/dev/uinput` 硬件虚拟触摸屏（Root 下绑定副屏 `uniqueId`，走完整内核 `evdev -> InputReader` 硬件管线）/ 系统官方无障碍手势（`AccessibilityService.dispatchGesture` + `setDisplayId`，免 Root 兼容）/ `IInputManager` 注入兜底」，并内置拟人微曲线、非等间隔抖动与平滑压力包络。
- **后台虚拟副屏与交互预览**：创建 `HDMI-Display` 拟真外接屏（20:9 预设，默认超低占用 `1280×576 @ 224dpi / 8fps`，可选 `1600×720 @ 12fps`、`1920×864 @ 15fps`、`2400×1080 @ 30fps`、`3200×1440 @ 30fps`），主界面支持实时预览并可进入全屏横屏手操，手操时可选自动暂停托管防止抢触控。
- **单应用音频隔离与异常自恢复**：优先通过系统单应用音量将和平精英音量设为 `0.0`（同时保持 `PLAY_AUDIO` / `TAKE_AUDIO_FOCUS` 为 `allow`，允许用户随时在系统音量面板手动调回），接口不可用时自动回退 `appops ignore`；停止、崩溃重启及开机（`BOOT_COMPLETED`）时自动恢复，设置页亦提供一键恢复按钮。
- **长时间挂机与防卡死保障**：
  - 可选 Root 后台低功耗限频（默认关闭；开启后通过 CPU 小核绑核 + `uclamp` / `/dev/cpuctl/ae_game` 降发热，停止时同步恢复）；
  - 支持 HyperOS / MIUI 后台白名单、0.8s 内核 `cgroup.freeze` 防冻结守护，以及副屏拉起后自动解除主屏游戏防误触（`gb_boosting=0`）；
  - 看门狗每 10 秒巡检：自动重置退出或滞留主屏的游戏实例、重启超 90 秒无心跳的托管线程、并在超 360 秒无对局进展或覆盖层卡死时自动强杀重拉游戏自愈。
- **全流程自动化闭环（双模式）**：
  - **常规掉分模式**：自动关闭启动公告、活动弹窗、赛事直播、残局重连及聊天/AI 助手等覆盖页（失败时多策略轮换逃逸）；可选自动切换最低帧率与强制单选经典海岛四人单排；大厅自动匹配与超时重匹配；出生岛可选自动跳「打歌舞」；上飞机自动取消跟随队友、开大地图识别红白航线与深海并规划最优入海策略（垂直俯冲 / 混合滑翔后俯冲 / 全程滑翔）；离机闭环飞海，意外落陆地时自动退局重开；落水解除冲刺锁沉入水下静等成盒；极速结算并关闭分享名次页，双帧复核实时统计累计掉分与当前段位。
  - **小黑屋刷时长模式**：自动切最低帧率、强制单选经典海岛四人并关闭自动匹配队友（保持匹配模式不切排位）；上飞机后延迟飞入陆地中段跳伞并分散落点；落地后进入局内活跃循环（持续斜向/直推移动、周期随机转向防卡墙、间歇跳跃翻越矮墙与蹲起、遇水自动调头游回岸边绝不下潜）；全状态优先拦截「小黑屋说明」弹窗，遭遇残局重连自动重连保时长，淘汰后自动结算续局，实时统计累计局内有效时长与局数。

### 环境要求

- Android 10 及以上（`minSdk 29`），`arm64-v8a` 设备
- 已启动并授权的 Shizuku，或已授予 Root 权限（核心挂机功能两者均支持；「后台低功耗限频」仅 Root 模式生效）
- 已安装国服和平精英（`com.tencent.tmgp.pubgmhd`）

### 构建 APK

- **依赖环境**：JDK 17、Android SDK（`compileSdk 36`，在 `autoeasypubgm/local.properties` 中配置 `sdk.dir`）、Android NDK `28.2.13676358` 与 CMake `3.22.1`、Gradle 9.x（也可直接使用 Android Studio 打开 `autoeasypubgm/`）。
- **自动拉取 OCR 运行时**：首次构建时，`fetchRapidOcrRuntime` 任务会自动从 GitHub Releases 下载并校验 SHA-256，提取 RapidOCR PP-OCRv6 的原生库与模型文件到构建目录。
- **构建命令**：

```bash
cd autoeasypubgm
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

构建完成后，Debug APK 输出路径为 `autoeasypubgm/app/build/outputs/apk/debug/app-debug.apk`。

### 使用方法

1. 安装并打开 AutoEasyPubgm。
2. 进入右上角「设置」，确认特权后端（使用 Shizuku 时先点击「授权 Shizuku」），按需调整分辨率预设、自动静音、后台低功耗限频（Root）、出生岛自动跳舞、自动设低帧率与海岛单排等开关。
3. 返回主界面点击「启动后台挂机」。
4. 挂机期间可直接在主界面预览，或点击预览区右上角「全屏」/ 下方「全屏横屏操作副屏」进入横屏手操。
5. 结束挂机时点击「停止挂机并关闭副屏」，自动停止托管、销毁虚拟屏并恢复游戏声音与 CPU 调度。

## 方案二：AutoJS6 前台挂机脚本（免 Shizuku / 免 Root）

### 核心特性与原理

- **独立开箱即用、零手工标定**：与原生 App 完全独立，无需 Root 或 Shizuku；运行时自动定位小地图、大地图、「离开」按钮、左摇杆与冲刺锁并在线标定视角转向灵敏度，按分辨率持久化缓存复用。
- **同步原生版核心策略与抗卡死能力**：
  - 自动关闭启动公告、活动弹窗、赛事直播、残局重连及聊天/AI 助手（吉事通/吉莉等）覆盖页，内置多策略渐进逃逸与 6 分钟无进展恢复；
  - 支持大厅自动切最低帧率、强制单选经典海岛（取消多选其他地图）与关闭自动匹配队友，以及出生岛自动跳「打歌舞」；
  - OpenCV 航线与深海规划支持垂直俯冲、`B_GLIDE_THEN_DIVE` 混合滑翔后俯冲与全程滑翔，结合 72 方向开阔外海射线避开内湾阻挡，机舱自动取消跟随队友，意外落陆地自动退局重开；
  - 落水解除冲刺锁并长按下潜静等成盒，结算支持诱饵分过滤与双帧稳定复核，实时统计累计掉分与当前段位。
- **无干扰状态悬浮窗**：窄条实时显示累计掉分、当前段位与运行状态。

### 安装与权限要求

1. 安装 [AutoJS6](https://github.com/SuperMonster003/AutoJs6/releases)（实测 `6.8.0`），无需 Root 或 Shizuku。
2. 在 AutoJS6 内「插件」页面安装以下 2 个官方插件：
   - `RapidOCR`（`plugin.rapidocr.ppocrv6`）
   - `OpenCV`（`plugin.opencv`）
3. 授予必需权限：
   - 无障碍服务（执行点击与滑动操作）
   - 屏幕截图 / 录制权限（画面识别与 OCR）
   - 悬浮窗权限（启动停止脚本与查看实时状态）
4. **HyperOS / MIUI 保活建议**：为 AutoJS6 与 RapidOCR 插件开启「自启动」并将省电策略设为「无限制」。脚本启动时会自动切至 AutoJS6 预热 RapidOCR 后切回游戏（全程约 1 秒），属于正常防冻结行为。

### 使用方法

1. 将 [easypubgm.js](easypubgm.js)（掉分）或 [easypubgm_blackroom.js](easypubgm_blackroom.js)（小黑屋刷时长）放入手机 AutoJS6 脚本目录（默认 `/storage/emulated/0/Documents/脚本`）。
2. 打开和平精英并停留在对应模式大厅（或已在进行中的小黑屋对局内）。
3. 通过 AutoJS6（或悬浮窗）启动对应脚本即可自动运行。

## 游戏设置建议（通用）

- **地图与模式**：排位模式，务必关闭匹配队友（App 版与脚本版均支持自动切换经典海岛四人单排）；优先选择四周环海的地图：经典海岛、主题海岛、度假岛、雨林、黄金岛。
- **画面设置**：流畅画质、低帧数（降低发热并提升识别速度）。
- **跳伞按钮**：「离开」按钮保持清晰、完全不透明。
- **其他设置**：关闭组队与好友邀请，防止弹窗遮挡结算界面。

## 仓库结构

```text
easy-pubgm/
├── autoeasypubgm/            # 原生后台虚拟副屏挂机 App（Kotlin / Java / JNI(C) / Gradle，内置 PP-OCRv6）
├── easypubgm.js              # AutoJS6 前台常规掉分脚本（免 Shizuku / 免 Root，独立使用）
├── easypubgm_blackroom.js    # AutoJS6 前台小黑屋刷时长脚本（免 Shizuku / 免 Root，独立使用）
├── assets/preview.jpg        # 运行效果预览图
└── README.md                 # 项目说明文档
```

## 使用说明 / 风险提示

- 本项目仅供学习与研究使用。
- 不同系统与游戏版本对虚拟显示及自动化操作的检测策略可能随更新变化，建议先使用小号测试验证后再长期运行。
