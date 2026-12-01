# AGENTS.md — 共享剪贴-卢（ClipDitto）

> 给 AI 编码代理的项目说明。改动代码前请先读完本文件。

## 项目概述

仿 Windows Ditto 的**安卓本地剪贴板记录工具**：悬浮球 + 剪贴板自动记录（文字/图片/音视频/文件）+ 无障碍点击粘贴 + 时间段清理 + zip 备份导入 + 局域网多设备同步。

- 包名 / namespace：`com.clipditto.app`
- 语言：Kotlin（纯 Kotlin，无 Java 源码）
- UI：传统 View 体系（XML 布局 + RecyclerView），**没有 Compose**

## 构建与运行

- 工具链：AGP 8.5.0 / Kotlin 1.9.24 / Gradle 8.7（`gradle-8.7/` 目录随仓库携带）/ JDK 17
- **本机 JDK 位置：`E:\environment\jdk21`（另有 `java1.8`），不要去别处找**；构建前设置 `JAVA_HOME=E:\environment\jdk21`（系统环境变量未配置 JAVA_HOME）
- `compileSdk 34`，`minSdk 26`，`targetSdk 34`
- 数据库：Room 2.6.1（**KSP**，不是 kapt）
- 常用命令（在项目根目录执行）：
  - 组装 debug 包：`./gradlew assembleDebug`（无 gradlew 时用 `gradle-8.7/bin/gradle`）
  - 安装到设备：`adb install -r app/build/outputs/apk/debug/剪贴板_v<versionName>.apk`
  - 无单元测试 / UI 测试目录，验证靠真机运行
- 打包产物文件名固定为 `剪贴板_v${versionName}.apk`（见 `app/build.gradle` 的 `applicationVariants` 配置），发版时在 `app/build.gradle` 里递增 `versionCode` 并改 `versionName`
- **发版**：根目录 `release.ps1` 一键完成"递增版本号 → 编译验证 → 提交 → 打 tag → 推送"，推送 tag 后 GitHub Actions（`.github/workflows/release.yml`）自动打包并把 `lscopy_v<tag>.apk` 传到 Releases。用法：`.\release.ps1 -Version 4.2 -Message "改动说明"`
  - 发版脚本跑完、tag 推送成功即视为完成，**不需要再去确认 GitHub Actions 是否打包成功 / 产物是否上传**

## 目录结构（app/src/main/java/com/clipditto/app/）

```
├── App.kt                        # Application 入口 + 通知渠道
├── data/                         # Room：ClipItem / ClipDao / ClipDatabase / ClipRepository（媒体落盘）
├── service/
│   ├── ClipboardService.kt       # 核心服务：剪贴板监听 + 悬浮球 + 悬浮面板 + 粘贴
│   ├── PasteAccessibilityService.kt  # 无障碍粘贴（对聚焦输入框执行 ACTION_PASTE）
│   ├── BootReceiver.kt           # 开机自启恢复监听
│   ├── ShizukuClipboard.kt       # Shizuku 桥接读取剪贴板
│   └── ClipboardShellService.kt  # Shizuku 用户服务（shell 权限）
├── sync/                         # 局域网同步：设备发现 / 服务端 / 客户端 / 设置
├── backup/BackupManager.kt       # zip 备份 / 导入（clips.json + 媒体文件）
├── ui/                           # MainActivity / DevicesActivity / HistoryAdapter / 悬浮窗视图
└── util/                         # FuzzySearch / StorageStats / TokenUtils / UrlUtils
```

另有 `app/src/main/aidl/` 下的 `IClipboardBridge.aidl`（Shizuku 桥接接口；AGP 8 需 `aidl true`，已开启）。

## 关键机制与坑（改动前必读）

- **Android 10+ 后台剪贴板限制**：系统禁止后台 App 读剪贴板。读取必须有窗口焦点，取巧方案是临时加 1px 透明悬浮窗抢焦点读取，读完立即移除（`ClipboardService.readClipboardSafely`）；另有 Shizuku 通道（`ShizukuClipboard` / `ClipboardShellService`）以 shell 身份直读。不要"简化"掉这段逻辑。
- **无 Shizuku 时后台完全不读剪贴板（2026-10-12 产品决策，勿改回）**：每次读取 = 添加/移除一次抢焦点的 1px 悬浮窗 = 一次真实的窗口焦点切换，无论触发条件收多紧，复制/滑动途中触发都会卡屏。现行策略：面板和主页都未打开时不做任何读取（`clipListener` 直接跳过、无障碍信号全部忽略），内容留在系统剪贴板里，等**打开悬浮面板**（`showPanel` 延迟 300ms 读一次）或**主页前台**（`MainActivity.onWindowFocusChanged` → `ingestForegroundClipboard`，前台直读不抢焦点）时补读入库。只有 Shizuku 通道保持实时监听（无障碍信号仅给 Shizuku 兜底轮询用）。
- **无障碍服务的 IPC 开销**：`TYPE_VIEW_TEXT_SELECTION_CHANGED` 在打字时每个按键都触发（光标移动、选区折叠），此时**不得** `obtain` 事件节点（一趟跨进程 IPC），直接按 `fromIndex == toIndex` 跳过；输入框追踪由聚焦/点击事件负责。
- **悬浮球没有闲置收缩功能**（已移除）：贴边收缩会压住手势导航的边缘返回触发区（视图 scale 只改视觉不改触摸热区）。减少遮挡请引导用户调设置里的小/透明度，不要加回自动贴边/缩窄类逻辑。
- **文字粘贴链路**：先写系统剪贴板 → 无障碍服务对聚焦的可编辑节点 `ACTION_PASTE`；无障碍未开启时降级为"复制到剪贴板手动粘贴"。
- **媒体粘贴**：经 `FileProvider` 暴露私有目录文件（配置在 `res/xml/file_paths.xml`），以 Uri 放回系统剪贴板。
- **媒体文件持久化**：复制入库时媒体拷贝到应用私有目录，删除记录（含按时间段批量删）必须同步删文件，见 `ClipRepository`。
- **BuildConfig 依赖**：Shizuku 用户服务用到 `BuildConfig.APPLICATION_ID` / `DEBUG`，已开 `buildConfig true`，不要关。
- `settings.gradle` 使用 `RepositoriesMode.FAIL_ON_PROJECT_REPOS`——仓库只能在 `settings.gradle` 声明，不要往模块级 build.gradle 加 `repositories`。
- **服务启停是异步的**：`start`/`stop` 都是发 intent，`isRunning` 要等服务创建/销毁后才变化。UI 按钮点按后立即刷新会读到旧状态，要先按目标状态显示、延迟 ~500ms 再校准（参考 `MainActivity.showListenTargetState`）。
- **PC 互传文件的 X-Enc 解密**：PC 端对已配对设备的互传 body 会用对方配对码做 XOR 流加密（`X-Enc: 1` + `X-Enc-Nonce` 头，SipHash-1-3 密钥流，8 字节块全局对齐）。`/fs/send` 与 `/recv` 接收时用**本机配对码**解密（`sync/XorTransferCipher.kt`，`copyExactly` 的 carry 保证 8 字节对齐），`/info` 响应带 `xenc: 1` 声明该能力（PC 只对声明支持的对端加密）；声明加密但 nonce 非法回 400，不落密文。算法绑定 Rust `DefaultHasher` 实现细节，PC 端若换哈希算法这里必须同步改。
- **文件共享接收进度**：`LanSyncServer` 边收边经 `FsReceiveHandler.onReceiveProgress`（`sync/RecvProgress.kt`）上报——RECEIVING 帧 100ms 节流、终态帧（DONE/FAILED/ABORTED/REJECTED）必发；`FileShareManager.progressUiHandler` 转发到文件共享页「接收中」面板（每文件下方一条进度条）。对方取消/断网时 `copyExactly` 抛 EOF/IOException → 标 ABORTED 并在面板显示「已中断」。页面在最后一个终态帧 800ms 后无新传输视为本次结束，弹 10 秒自动关闭的汇总窗并清面板。
- **确认期间的对端取消监视**：body 落临时文件后才等用户确认（30/120 秒），这期间服务线程不读 socket，对方取消发送（断开连接）本来感知不到。`awaitWithPeerWatch` 在等待确认时用 300ms 读超时轮询对端连接，断开即回调 `FsReceiveHandler.cancelPending/cancelPendingBatch` 撤销待确认（`FileShareManager.cancelUiHandler` 移除待接收行、释放等待锁），并按 ABORTED 上报进度。批量等待句柄 BatchWaiter 存发送方 batchId 供撤销匹配。

## 代码约定

- 注释、提交信息、面向用户的字符串用**中文**；APK 文件名也含中文。
- **所有面向用户的提示内容必须使用中文**：Toast、对话框标题/正文/按钮、通知、状态栏文字、按钮文字、空列表提示等一律中文，新增代码不得出现英文提示（Shizuku 等产品专名除外）。
- 新增依赖前先确认 mavenCentral / google 已有版本，尽量复用现有库（material / recyclerview / lifecycle / room）。
- 改 Room 实体（`ClipItem`）意味着数据库迁移：同步更新 `ClipDatabase` 的 version 和迁移逻辑。
- 悬浮窗相关 UI 在 `service/ClipboardService.kt` 内动态构建 + `res/layout/view_floating_*.xml`，改动时注意悬浮球拖动/单击展开的手势逻辑。
- 设置项统一走 `util/AppSettings.kt`（存 "settings" SharedPreferences），新增设置项在这里加读写方法，并在 `ui/SettingsActivity.kt` 暴露入口。

## 仓库内其他文件

- `start-shizuku.ps1` / `start-shizuku.bat`：一键为所有 adb 连接设备启动 Shizuku 服务的辅助脚本（开发调试用，非 App 组成部分）。
- `shizuku-v13.6.0.apk`：调试用的 Shizuku 安装包，勿删。
- `README.md` / `README.en.md`：用户向说明，功能变更后需同步更新。

## 关联项目

- **PC 端项目（copy-pc）**：`F:\workspace\my\vscode\copy-pc`。需要查看/对照 PC 端代码（如 `/recv` 文件发送协议、relay 中继等）时从这里找。

## 排障备忘

- **GitHub 默认直连，代理仅作临时后备**：clone / fetch / push 一律直连（origin 走 SSH `git@github.com:duangdangding/android-copy.git`）。仅当直连确实失败（网络封锁、DNS 污染等）时才临时切代理，用完即切回直连，不要留下代理配置常驻。
