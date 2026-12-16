# 新应用架构（AstrBot Android v2）

- 内核：PRoot（arm64）+ Ubuntu rootfs + AstrBot（4.29.x，arm64 Python venv）+ NapCat（注入官方 Linux QQ 的 Electron 主进程）+ Linux QQ。
- 控制面全部重写：Kotlin + Compose + 新的状态机/监督/配置/存储/迁移/UI。
- 约束：不破坏 arm64 原生路线；不修改 AstrBot 上游代码；NapCat 按原许可分发；QQ 不随 APK 分发。

## 1. 模块划分与依赖方向

```
:app                  Application、MainActivity、导航宿主、通知、权限引导、DI 装配
:core-model           纯 Kotlin 领域模型/状态/命令/错误码（无 Android 依赖）
:core-storage         私有目录布局、原子写、导入导出（SAF）、容量检查
:core-config          App 配置 schema、AstrBot cmd_config.json / plugin config 适配、密钥存储
:core-logging         RotatingLog、SecretRedactor、LogCategory、导出
:core-runtime         PRoot 启动器、进程监督、状态机、端口、健康探测、服务适配器、资产校验
:core-design          Compose 主题、颜色/字号/间距 token、通用组件（按钮、卡片、开关、错误条）
:feature-home         首页（运行概览 + 扫码接管入口卡片）
:feature-qq           QQ/NapCat 安装与接管、登录与 OneBot 状态、自动好友开关
:feature-astrbot      AstrBot 服务页、提供商预置、人设、会话默认值
:feature-desktop      桌面/noVNC 入口、VNC 状态
:feature-settings     存储、日志、诊断、语言、关于与许可
:runtime-assets       只读资产（rootfs/desktop/napcat/presets 脚本与校验清单），不带代码
```

依赖规则（由 Gradle 强制，禁止反向依赖）：

- `:feature-* → :core-runtime（仅 RuntimeFacade 接口）、:core-design、:core-model`；feature 之间**不互相依赖**。
- `:core-runtime → :core-storage、:core-config、:core-logging、:core-model`，不依赖 Compose/Activity。
- `:core-config → :core-storage、:core-model`；`:core-logging` 不依赖其它 core。
- `:app` 是唯一允许同时依赖所有模块并组装导航的地方。
- 所有 `RuntimeController` 风格的全局单例取消：由 `:app` 创建 `RuntimeFacade` 并在 `Application` 中持有；Activity 只拿接口。

## 2. 关键接口（core-runtime 对外）

```kotlin
// 对外唯一入口，feature 层只能依赖这个接口
interface RuntimeFacade {
    val snapshot: StateFlow<RuntimeSnapshot>
    val logs: Flow<LogRecord>                      // 已脱敏
    suspend fun execute(command: RuntimeCommand): OperationOutcome
    fun cancel(operationId: OperationId)
    suspend fun exportDiagnostics(destination: Uri): Result<Unit>
}

sealed interface RuntimeCommand {
    data class InitializeRuntime(val allowNetwork: Boolean) : RuntimeCommand
    data class InstallDesktop(val source: DesktopSource) : RuntimeCommand
    data class InstallQq(val source: QqSource) : RuntimeCommand
    data class StartService(val id: ServiceId, val reason: StartReason) : RuntimeCommand
    data class StopService(val id: ServiceId) : RuntimeCommand
    data object TakeOverQq : RuntimeCommand                 // 确保 QQ → 启动 NapCat → 开桌面
    data class ApplyPresets(val mode: PresetMode) : RuntimeCommand
    data class SetAutoApproveFriend(val enabled: Boolean) : RuntimeCommand
    data object Reconcile : RuntimeCommand
}

data class RuntimeSnapshot(
    val phase: OverallPhase,                 // 见 §4
    val environment: EnvironmentState,       // RuntimeInstalled / DesktopInstalled / QqInstalled / NapCatReleased
    val services: Map<ServiceId, ServiceState>,
    val qq: QqState,                         // LoggedOut / WaitingScan / Online(uin) / Offline
    val oneBot: OneBotState,                 // ports 3001/6199 listening + reverse ws connected
    val activeOperation: OperationInfo?,     // id/命令/开始时间/阶段文案
    val lastError: Failure?,
    val presets: PresetSummary,              // providers/plugins/templates/friend 状态摘要
    val storage: StorageSnapshot
)
```

服务适配器接口（每个服务实现一份，状态机只调它）：

```kotlin
interface ServiceAdapter {
    val id: ServiceId
    suspend fun install(progress: (InstallPhase) -> Unit): InstallResult
    fun launchSpec(): LaunchSpec              // 命令/env/cwd/是否 PRoot/所需 DISPLAY
    suspend fun healthCheck(): HealthResult   // 必须 <= 2s，可取消
    suspend fun onStop(force: Boolean)        // 先优雅，超时由监督器 SIGKILL
}
```

`ServiceId = ASTRBOT | DESKTOP | NAPCAT`（QQ 进程归 NAPCAT 管理；DESKTOP 为 Xvfb+fluxbox+x11vnc+websockify 组合）。

## 3. 运行时资源与路径

| 用途 | 路径（App 私有 filesDir 下） | 备注 |
| --- | --- | --- |
| PRoot rootfs | `runtime-data/ubuntu/` | 由 bootstrap 资产释放；带 `.astrbot-bootstrap.json` 版本标记 |
| 持久用户数据 | `persistent/astrbot/data/`、`persistent/manager/`、`persistent/home/` | 备份/迁移只针对这里；权限 0700 |
| 桌面扩展 | `manager/extensions/desktop/`（guest 内 `/manager/extensions/desktop`） | 权限 0700（`448`） |
| NapCat | `manager/extensions/napcat/` | 权限 0700；QQ 安装产物在 desktop 目录下 |
| 预置脚本/清单 | `manager/extensions/presets/` | 只读来源为资产 |
| 日志 | `logs/<category>/` | RotatingLog 1 MiB × 2 归档 |
| 临时 | `cache/`、`cache/guest-shm`、`cache/proot-tmp` | 可随时清 |

规则：持久层只允许原子写（临时文件 + `fsync` + rename）；跨层路径不得硬编码 `filesDir`，统一由 `core-storage` 的 `StorageLayout` 提供。

## 4. 运行时状态机（唯一写者）

状态机由 `:core-runtime` 单协程持有，命令经 `Channel(UNLIMITED)` 串行执行（等价旧版 `operationLock`，但可显式取消和超时）。对外状态 `OverallPhase`：

`Uninitialized → Installing → Ready(Idle | Running | Degraded) → Failed`，另有 `Recovery`。

### 4.1 服务状态（每个 ServiceId 独立）

| 状态 | 含义 | 离开条件 |
| --- | --- | --- |
| `Stopped` | 未运行且非期望运行 | `StartRequested` |
| `Starting` | 进程已派生，等待健康通过 | `HealthOk` → Running；超时/退出 → Failed/Crashed |
| `Running` | 健康探测持续通过 | `HealthFail`×阈值 → Degraded；进程退出 → Crashed；`StopRequested` → Stopping |
| `Degraded` | 进程存活但探测失败 | 连续 3 次成功 → Running；退出 → Crashed |
| `Stopping` | 已发终止信号 | 优雅退出或 8s 超时后强杀 → Stopped |
| `Crashed` | 非预期退出 | 退避计时到 → Starting（自动重启，最多 4 次）；`StopRequested` → Stopped |

事件：`StartRequested/StopRequested/HealthOk/HealthFail/ProcessExited(code)/StopTimeout/BackoffElapsed/ForceStop`。

超时与预算（可配置，默认值）：

- 启动健康超时：ASTRBOT 300s、NAPCAT 180s、DESKTOP 60s；超时后保留进程但标记 `Degraded`，并给出可读错误（不静默）。
- 停止：优雅 8s → SIGTERM 组 → 再 3s → SIGKILL 进程组；禁止按端口杀未知进程。
- 退避：2s / 5s / 15s / 60s，连续 4 次失败后进入 `Crashed` 不再自动拉起，需用户点重试。
- 操作串行：任意时刻只有 1 个 `activeOperation`；新命令入队；`StopService` 可取消同服务的启动/安装操作（取消后必须恢复到一致状态：临时文件删除或 `.part` 保留可续）。
- 恢复：App 进程重建时读 `persistent` 中的期望状态与锁文件，若端口仍被前次残留进程占用则先尝试优雅结束（仅当 PID 记录匹配我们启动的进程），否则报端口冲突。

### 4.2 整体编排规则

- `Reconcile`：按顺序检查环境 → 应用预置（AstrBot 运行中则只做 provider 的 `deferred` 跳过写盘，见 §7）→ 恢复期望运行的服务；服务按 `ASTRBOT → DESKTOP → NAPCAT` 顺序启动，前一个进入 `Running`（或超时降级）再启动下一个，避免同时解压/校验造成的峰值。
- `TakeOverQq`：预检 Desktop 已装 → 若 QQ 未装则安装（内置资产优先 → 镜像/官方，带整包 SHA 校验）→ 释放 NapCat 包（校验 SHA-256）→ 写 OneBot/AstrBot 配置 → 注入 QQ `resources/app` → 启动 DESKTOP → 启动 NAPCAT → 待 `NAPCAT.Running` 后 UI 自动打开桌面（二维码页）。
- 预置写盘在服务启动**之前**执行；AstrBot 处于 `Starting/Running/Degraded` 时，`cmd_config.json` 与插件配置写入返回 `deferred:astrbot-running`，不更新删除台账。

## 5. 进程监督（ProcessSupervisor）

- 每个服务一个 `ManagedProcess`：记录 `pid`、`pgid`、`launchSpec hash`、启动时间、最近退出码；进程退出通过 `Process.waitFor()` 协程 + 定时 `kill(pid, 0)` 双保险检测。
- 进程组管理：启动用 `setsid`/等价方式建独立进程组；停止先向组发 SIGTERM，再 SIGKILL，避免遗留子进程。
- 孤儿清理：启动前写 `run/<service>.pid`（含 bootId + 启动命令行 hash），下次启动仅清理 hash 匹配且仍在运行的旧进程；不碰未知进程。
- 端口占用：`PortAllocator` 在启动前对目标端口 `bind(127.0.0.1, port)` 探测；冲突时等待最多 15s（前次进程清理窗口），仍冲突则失败并提示占用端口，不自动改端口（端口写进 AstrBot/NapCat 配置，需一致）。
- 内存/日志节流：`ResourceMonitor` 采样 15s（仅前台可见时 UI 订阅）；`RotatingLog` 每类 1 MiB × 2 归档；guest 侧日志由保留策略按天/大小清理。

## 6. 端口与健康探测

| 端口 | 默认 | 用途 | 健康判定 |
| --- | --- | --- | --- |
| 6185 | AstrBot Dashboard | 用户 WebUI | HTTP GET `/` 200，或 TCP 可连 + 200 |
| 3001 | NapCat OneBot 正向 WS | 本地 OneBot 服务 | HTTP GET `/` 返回 426（升级要求）或 WS 握手成功 |
| 6199 | AstrBot 反向 WS 监听 | aiocqhttp 反向 | TCP connect 成功 + 可选 `OneBot` 在线状态 |
| 5920 | x11vnc | 桌面 | TCP connect |
| 6081 | noVNC/websockify | 二维码/桌面页面 | HTTP GET `/vnc.html` 200 |
| 6082 | 桌面 LAN（可选） | 局域网访问 | 仅在开启时检测 |

探测策略：TCP 快速探测每 3s（Running 态），失败累计 3 次进入 `Degraded`；HTTP/WS 语义探测每 15s。探测全部带 2s 超时且可取消，避免阻塞状态机。

## 7. 配置与预置

### 7.1 App 配置（`persistent/manager/app-config.json`，`core-config` 拥有）

```json
{
  "schemaVersion": 1,
  "desired": { "ASTRBOT": true, "DESKTOP": false, "NAPCAT": false },
  "ports": { "astrbot": 6185, "onebot": 3001, "astrbotReverse": 6199, "vnc": 5920, "novnc": 6081, "desktopLan": 6082 },
  "desktop": { "lanEnabled": false, "lanPort": 6082 },
  "presets": {
    "ledgerVersion": 1,
    "appliedSources": [], "appliedProviders": [],
    "templates": "applied|reapplied|applied-unverified|rolled-back|failed|already",
    "patchAttempts": 0, "patchAt": 0,
    "plugins": "installed|already|updated|partial:kept-user:N",
    "friendDefaults": "written|already|deferred:astrbot-running",
    "detail": null
  },
  "autoApproveFriend": true,
  "logLevel": "info",
  "language": "system"
}
```

- 写入统一：`AppConfigStore.update { }`（读-改-原子写，串行 Mutex；写入后读回校验）；损坏时保留 `.corrupt-<ts>` 并从 `.bak` 恢复，恢复失败进入只追加模式（不把缺失条目判断为用户删除）。
- 预置台账（providers 的 `appliedSources/appliedProviders`）与配置同文件保存，带 `.bak` 与 `configDigest`（写入时记录 `cmd_config.json` 指纹；读取时若指纹变化且条目缺失，视为外部覆盖而不是用户删除，从而可重建一次）。
- 预置写入顺序：读 `cmd_config.json` → 只在 AstrBot 停止态写 → 读回校验 → 仅对读回确认的 id 记台账。
- 模板补丁（`astrbot/core/config/default.py`）：JS/Kotlin 侧只调用随包的 Python 脚本（AST 定位、插入尾部带逗号、`compile` + 运行时导入校验、失败 `--restore`），每次启动只做标记检查，标记不存在才执行；连续失败按 `patchAttempts` 限流（2 次/24h）。
- 人设：唯一写入源是预置插件（`handled` 台账 + 默认人格只写一次）；App 不写 SQLite。自动好友：唯一配置在 `data/config/astrbot_plugin_auto_friend_request_config.json`，键缺失/null 才写 `true`；UI 开关写该文件并读回。
- provider 预置源：保持 `provider_sources` 4 个 + `provider` 13 个，全部 `enable=false`；镜像/官方源地址与摘要放资产 `provider-presets.json`，升级前跑校验脚本。

### 7.2 密钥与凭据（`core-config` 的 `SecretStore`）

- App 生成的 NapCat OneBot token（`napcat-` + 24 hex）、AstrBot 本地会话 secret（64 hex）：落 `persistent/manager/secrets/`，权限 0600；可用时用 Android Keystore 的 AES-GCM 包装（minSdk 26 支持）；不可用时退回私有目录 0600。
- 不写入日志：`SecretRedactor` 对 password/token/Bearer/Authorization/QQ 登录链接/二维码做替换；日志写入时脱敏，导出时再次脱敏。
- 用户 API key（OpenCode/CommandCode）仍保存在 AstrBot `cmd_config.json`，由用户 WebUI 录入；App 只展示脱敏值，不复制到 App 配置。

## 8. 权限与组件

- Manifest：`INTERNET`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`、`POST_NOTIFICATIONS`、`WAKE_LOCK`、`RECEIVE_BOOT_COMPLETED`（可选，默认关闭自启）、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（仅引导页）、`REQUEST_INSTALL_PACKAGES`（仅手动更新）。
- 组件导出：`MainActivity`（launcher，exported）；FGS `RuntimeForegroundService`（exported=false）；FileProvider（`${applicationId}.exports`，exported=false + grantUriPermissions）；不声明 AccessibilityService、ShizukuProvider、BootReceiver 除非后续模块引入。
- 网络安全：`network_security_config` 默认 `cleartextTrafficPermitted=false`，仅 `localhost/127.0.0.1/::1` 允许明文（本地 WebUI/noVNC/OneBot）。外网下载/更新强制 HTTPS。
- 存储：不申请存储权限；导入/导出走 SAF（`ACTION_OPEN_DOCUMENT`/`ACTION_CREATE_DOCUMENT`），持久化 URI 权限。

## 9. UI 与导航

- 单 Activity（`MainActivity`）+ Navigation Compose，类型安全路由：

```
Home
QqTakeover            (QQ/NapCat 状态、扫码入口、好友请求开关)
QqLogs
AstrBot               (服务控制、Dashboard 入口、提供商预置入口)
Providers             (OpenCode / CommandCode 条目与说明)
Personas              (8 个预置人设说明，只读；编辑跳 WebUI)
Desktop               (noVNC 打开/密码/局域网，仅按需创建 WebView)
Settings
  ├─ Storage
  ├─ Diagnostics
  ├─ Migration        (旧版导出包导入说明/操作)
  ├─ Language
  └─ About            (版本、许可、来源声明)
```

- 状态：ViewModel 暴露 `StateFlow<UiState>`，从 `RuntimeFacade.snapshot` `map`/`combine`；写操作只能经 `execute()`。
- 页面轮询：NapCat 页 2s tick（登录查询每 3 tick），Desktop 页 5s，首页资源 15s 且 `repeatOnLifecycle(STARTED)`；退后台停止。
- WebView 宿主：仅在 Desktop / AstrBot Dashboard 路由创建，`onDestroy` 执行 `stopLoading + removeView + destroy`；不注入 JS 桥接口，仅允许 `127.0.0.1/localhost` 导航。
- 设计系统：`core-design` 提供 `AppTheme`（Material3 + 明暗 + 字号 token）、`AppButton`、`StatusBadge`、`SectionCard`、`ErrorBanner`、`ProgressRow`；页面不允许直接写颜色/尺寸常量。

## 10. 错误模型与降级

```kotlin
data class Failure(
    val code: FailureCode,          // 稳定枚举，用于测试与埋点
    val messageKey: String,         // i18n key
    val detail: String?,            // 已脱敏的可读细节，最多 200 字
    val retryable: Boolean,
    val stage: RuntimeStage
)
```

- 安装/校验失败统一收敛到单行原因（脚本侧约定 `RC=65` + 一行 JSON；UI 只显示本地化前缀 + 原因），不直出堆栈。
- 降级策略矩阵：

| 故障 | 降级行为 | 用户可见 |
| --- | --- | --- |
| 桌面/QR 页面打不开 | NapCat 仍可启动，卡片显示「桌面未运行」+ 一键重试 | 是 |
| AstrBot 未启动 | NapCat 可单独运行，首页提示 AstrBot 不可用 | 是 |
| 预置模板补丁失败 | 回滚 `default.py`，provider 预置仍生效 | 是（状态页可查） |
| 更新检查失败 | 仅记录日志，不阻塞任何启动 | 否（诊断页可查） |
| 日志目录满 | 停止写日志并提示清理，不影响运行 | 是 |
| 磁盘不足 1 GiB | 阻止 QQ 安装与运行时初始化 | 是 |
| 蓝牙/网络断开 | 不自动重启本机服务；下载任务失败可重试 | 是 |

- 所有用户可见错误必须带「下一步动作」（重试 / 打开日志 / 手动选本地包 / 重启服务）。

## 11. 测试口径

- `:core-model`、`:core-config`、`:core-runtime` 的纯逻辑用 JVM 单测（状态机转移表、监督退避、台账合并、配置 schema 迁移）。
- 脚本契约用 fixture：QQ deb 校验（普通/`AnnAssign` 无关，主要是 ar/摘要/md5sums/截断/注入/超时）、模板补丁（普通 dict / `AnnAssign` / `**EXTRA` / 坏补丁回滚）。
- 真机验收按 `migration-plan.md` §6 验收矩阵执行；任何「未在真机跑过」的结论必须标注 `UNVERIFIED`。
