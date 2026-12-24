# Easy PUBG Mobile

和平精英全自动掉分工具，单局实测约 3.5 ~ 4 分钟（含出生岛倒计时）。

![preview](./assets/preview.jpg)

当前提供两种方案：

- **方案一：AutoEasyPubgm 原生后台挂机 App（推荐）**（[autoeasypubgm/](autoeasypubgm/)）：独立 Android App，无需 AutoJS6 及任何外部插件，内置离线 PP-OCRv6 与纯 Kotlin 视觉/航线引擎，支持 Shizuku（免 Root）与 Root 后台虚拟副屏挂机。
- **方案二：AutoJS6 前台挂机脚本（免 Shizuku / 免 Root）**（[easypubgmv2.js](easypubgmv2.js)）：无需 Root 也无需 Shizuku，适合仅安装 AutoJS6 前台运行。

## 方案一：AutoEasyPubgm 原生后台挂机 App（推荐）

### 核心特性

- **独立免 AutoJS6**：内置离线 RapidOCR (`PP-OCRv6`) 与纯 Kotlin CV/航线规划引擎，无需安装 AutoJS6、OpenCV 或任何外部 OCR 插件。
- **双特权后端**：默认 `auto` 模式优先使用 Shizuku（UID 2000，免 Root），不可用时自动回退 Root（UID 0），也可在设置页手动切换。
- **后台虚拟副屏与交互预览**：创建 `HDMI-Display` 拟真外接屏（20:9 预设，默认 `1920×864 @ 336dpi / 20fps`，可选 `1600×720`、`2400×1080`、`3200×1440`），主界面支持实时预览并可直接全屏横屏手操，手操时自动暂停托管防止抢触控。
- **音频隔离与异常自恢复**：自动屏蔽游戏音频（`PLAY_AUDIO` / `TAKE_AUDIO_FOCUS`），停止、崩溃重启及开机（`BOOT_COMPLETED`）时自动恢复；设置页也提供一键恢复游戏声音按钮。
- **长时间挂机保障**：内置看门狗自动重拉已退出的游戏进程并重启超 90 秒无心跳的托管线程；支持 HyperOS / MIUI 后台白名单与 0.8s 内核 `cgroup.freeze` 防冻结守护；副屏拉起游戏后自动解除主屏游戏防误触（`gb_boosting=0`）。
- **全流程自动化闭环**：自动关闭启动公告/活动/重连弹窗，可选自动切换最低帧率与经典海岛四人单排；大厅自动匹配与超时重匹配；出生岛可选自动跳「打歌舞」；上飞机开大地图识别红白航线与深海并执行 72 方向开阔外海射线规划；离机后依据顶部指南针闭环飞海；落水后解除冲刺锁并长按下潜沉入水下静等成盒；极速结算并自动关闭分享战绩页，实时统计累计掉分与当前段位。

### 环境要求

- Android 10 及以上（`minSdk 29`），`arm64-v8a` 设备
- 已启动并授权的 Shizuku，或已授予 Root 权限
- 已安装国服和平精英（`com.tencent.tmgp.pubgmhd`）

### 构建 APK

- **依赖环境**：JDK 17、Android SDK（`compileSdk 36`，在 `autoeasypubgm/local.properties` 中配置 `sdk.dir`）、Gradle 9.x（也可直接使用 Android Studio 打开 `autoeasypubgm/`）。
- **自动拉取 OCR 运行时**：首次构建时，`fetchRapidOcrRuntime` 任务会自动从 GitHub Releases 下载并校验 SHA-256，提取 RapidOCR PP-OCRv6 的原生库与模型文件到构建目录。
- **构建命令**：

```bash
cd autoeasypubgm
gradle testDebugUnitTest
gradle assembleDebug
```

构建完成后，Debug APK 输出路径为 `autoeasypubgm/app/build/outputs/apk/debug/app-debug.apk`。

### 使用方法

1. 安装并打开 AutoEasyPubgm。
2. 进入右上角「设置」，确认特权后端（使用 Shizuku 时先点击「授权 Shizuku」），按需调整分辨率预设、自动静音、出生岛跳舞、自动切最低帧率与海岛四人单排等开关。
3. 返回主界面点击「一键启动挂机（虚拟屏 + 游戏 + 原生托管）」。
4. 挂机期间可直接在主界面预览或点击「全屏操作」进入横屏手操，手操会自动暂停托管。
5. 结束挂机时点击「停止全部并销毁虚拟屏」，自动停止托管、销毁虚拟屏并恢复游戏声音。

## 方案二：AutoJS6 前台挂机脚本（免 Shizuku / 免 Root）

### 核心特性与原理

- **零手工标定、开箱即用**：无需手动测坐标或修改脚本常量，运行时自动定位小地图、大地图、「离开」按钮、左摇杆与冲刺锁并在线标定视角转向灵敏度，按分辨率持久化缓存复用。
- **OpenCV 智能航线与最优入海规划**：上飞机后自动开大地图识别红白航线、飞机位置与自适应深海区域，结合 72 方向开阔外海射线算法避开内湾与半岛阻挡，选择直通外海的最优航向与飞行策略。
- **全流程闭环执行**：大厅自动匹配与超时重匹配 -> 上飞机规划后秒跳 -> 顶部指南针闭环飞海 -> 落水解除冲刺锁下潜成盒 -> 极速结算并统计累计掉分与当前段位。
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

1. 将 [easypubgmv2.js](easypubgmv2.js) 放入手机 AutoJS6 脚本目录（默认 `/storage/emulated/0/Documents/脚本`）。
2. 打开和平精英并停留在排位大厅界面。
3. 通过 AutoJS6（或悬浮窗）启动 `easypubgmv2.js` 即可自动运行。

## 游戏设置建议（通用）

- **地图与模式**：排位模式，务必关闭匹配队友（App 版可开启自动切换经典海岛四人单排）；优先选择四周环海的地图：主题海岛 / 经典海岛、度假岛、雨林、黄金岛。
- **画面设置**：流畅画质、低帧数（降低发热并提升识别速度）。
- **跳伞按钮**：「离开」按钮保持清晰、完全不透明。
- **其他设置**：关闭组队与好友邀请，防止弹窗遮挡结算界面。

## 仓库结构

```text
easy-pubgm/
├── autoeasypubgm/        # 原生后台虚拟副屏挂机 App（Kotlin / Gradle，内置 PP-OCRv6）
├── easypubgmv2.js        # AutoJS6 前台挂机脚本（免 Shizuku / 免 Root）
├── assets/preview.jpg    # 运行效果预览图
└── README.md             # 项目说明文档
```

## 使用说明 / 风险提示

- 本项目仅供学习与研究使用。
- 不同系统与游戏版本对虚拟显示及自动化操作的检测策略可能随更新变化，建议先使用小号测试验证后再长期运行。
