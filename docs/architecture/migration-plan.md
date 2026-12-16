# 迁移方案（旧版 → 新应用）

> 说明：工期均为**量级**，不是承诺；所有旧版行号/路径以 10068 仓库为准。本轮不改 `旧版仓库`。

## 1. 迁移原则

1. **内核保留、外壳重写**：AstrBot / NapCat / Linux QQ / PRoot 保持原状；Android 端只重写控制面。
2. **规格化迁移**：旧版里被验收过的规则（QQ deb 校验、NapCat 注入、预置台账、模板补丁、人设、自动好友）沉淀为「规格 + 验收用例 + fixture」，新实现必须逐条通过。
3. **并存不覆盖**：新包名、新签名、独立数据目录；不读写旧版私有目录。
4. **默认重建、可选导入**：新用户/升级用户默认重建（重新装 QQ、重新扫码）；需要保留 AstrBot 配置/人设/预置时走导入通道。
5. **许可证不变**：AstrBot（AGPL-3.0）、NapCat（Limited Redistribution License）与 QQ（不随 APK 分发、不二次分发安装包）义务随新包保留。

## 2. 旧 → 新组件映射表

图例：**复用**=资产/二进制/脚本原样沿用；**规格复用**=保留行为契约与测试，代码重写；**重写**=按新架构重新实现；**丢弃**=v1 不做。

| 旧组件（路径） | 处置 | 新位置 | 理由 / 契约要点 |
| --- | --- | --- | --- |
| PRoot 原生库 `jniLibs/arm64-v8a/{libproot.so,libproot-loader.so,libproot-loader32.so,libtalloc.so,libprocess-runner.so,libandroid-shmem.so}` | 复用（二进制） | `:core-runtime` 的 jniLibs | 与 PRoot 补丁版本强绑定，重写成本高且无收益；PoC 需验证 16KB 页对齐与 Android 15+（R6） |
| `libterminal-runner.so` | 丢弃（v1） | — | Terminal 功能移出 v1 |
| Bootstrap 资产与布局（`assets/bootstrap/arm64-v8a/ubuntu.tar.bin`、`.astrbot-bootstrap.json`、`launch` 环境） | 规格复用 + 重写类 | `:core-runtime` `BootstrapInstaller` | 资产太大不能进 git，走构建期校验的受控下载/本地缓存；保留「校验后释放 + marker 版本」语义 |
| `BootstrapRuntime.kt`、`GuestDns.kt` | 重写 | `:core-runtime` | 原类职责过多（启动/安装/执行/下载）；拆分 `ProotLauncher`、`GuestDns`、`AssetInstaller`；DNS 逻辑保留规格 |
| `RuntimeService.kt`、`RuntimeController.kt`（~1300 行） | 重写 | `:core-runtime` `RuntimeForegroundService` + `RuntimeFacade` + `RuntimeStateMachine` | 旧实现单体、字符串 action、隐式状态；新实现显式命令/状态机、可取消、有超时预算 |
| `core/ProcessSupervisor.kt`、`RestartPolicy.kt`、`HealthPollingPolicy.kt`、`OperationGate.kt`、`ServiceState.kt` | 规格复用 + 重写 | `:core-model` + `:core-runtime` | 策略表（退避、阈值、健康间隔）与单测直接迁移；实现接入新状态机 |
| `core/RotatingLog.kt`、`SecretRedactor.kt` | 规格复用 + 重写 | `:core-logging` | 容量/归档/脱敏规则与正则必须等价；导出再脱敏 |
| `DesktopRepository.kt`、`DesktopEngine.kt`、`DesktopDownload.kt` 及 guest 脚本 `assets/runtime/desktop/{install.py,desktop.sh,qq.sh,lan.sh,processes.py,guest_compat.c,proc_locks.py,sources.json}` | 脚本**复用**，Kotlin **重写** | `:core-runtime` `DesktopAdapter` + `runtime-assets/desktop/` | 脚本在 PRoot 内已跑通 Xvfb/Electron 兼容与运行账本（`processes.py`）；`install.py` 的 QQ 校验链（ar 结构→身份→pinned/镜像 SHA→md5sums→dpkg-deb 超时→单行 `ASTRBOT_QQ_ERROR` rc=65）作为验收契约保留 |
| QQ deb 候选与摘要（`sources.json` 官方固定包 + 镜像 3.2.32-51802 + 兼容表 3.2.34/3.2.36/3.2.32） | 规格复用 | `:core-config` 资产 | 保留固定摘要校验；镜像 URL 依赖第三方再分发，PoC 阶段复核合规（R7） |
| `NapCatRepository.kt`、`NapCatEngine.kt`、`assets/runtime/napcat/napcat.sh`、内嵌 `NapCat.Shell-4.18.41-linux-arm64-rebuild.zip`（SHA-256 `2473cc7d…cecc`） | 包与脚本**复用**；Kotlin **重写** | `:core-runtime` `NapCatAdapter` + `runtime-assets/napcat/` | 注入协议固定：`resources/app/package.json main=./loadNapCat.js`、`package.original.json` 备份、`detach()` 还原、`reconcileInjection()`；新实现补齐「与预置/桌面互斥」「不可同时注入两份」 |
| 预置 provider：`provider-presets.json`、`apply_provider_presets.py` | 资产复用；合并逻辑重写 | `:feature-astrbot` + `:core-config` | 保留 4 源 13 模型、全部 `enable=false`、只追加缺失 id；新实现纳入已修正规则：AstrBot 运行中返回 `deferred:astrbot-running`、写入后读回确认、只对确认 id 记台账、用户删除不复活、台账损坏保护（`.corrupt` + `.bak` + 只追加） |
| 模板补丁：`patch_provider_templates.py`、`verify_provider_templates.py`、`config-template-snippet.json` | 脚本复用（含 10066 修正） | `runtime-assets/presets/` | 契约：AST 定位（`Assign`/`AnnAssign`、末尾 `**kwargs`）、尾部逗号、二次 parse+compile、运行时真导入校验 4 键为 dict、失败回滚、源文件零改动 rc=6、`applied-unverified` 重验、失败限流 |
| 人设插件 `personas/plugin/{main.py,metadata.yaml,personas.json}` | 复用 | `runtime-assets/presets/personas/plugin/` | 唯一写 SQLite 的组件；`handled` 台账、默认人格只写一次、改/删不覆盖不复活；规格：8 个中文人设、默认「可爱」 |
| 自动好友插件 `astrbot_plugin_auto_friend_request/{main.py,metadata.yaml,_conf_schema.json}` | 复用 | `runtime-assets/presets/plugins/astrbot_plugin_auto_friend_request/` | 只处理 `aiocqhttp` + `request_type=friend`，调 `set_friend_add_request(approve=true)`；无适配器时重试不锁死；同 bot 只注册一次 |
| `PersonaRepository.kt`（旧恢复日志） | 丢弃 | — | 旧版编辑中断恢复机制；新架构不写 SQLite，不迁移 `operations/persona.json` |
| `WebUiActivity.kt`、`DesktopWebUiActivity.kt`、`CpolarWebUiActivity.kt`、`BrowserScale.kt` | 重写 | `:feature-runtime` 统一 `LocalWebViewPage` | 统一 WebView 宿主生命周期（onDestroy 销毁）、仅允许回环地址导航；去掉 Cpolar 专用页 |
| `AstrBotLocalSession.kt`、`WebUiCredentials.kt` | 规格复用 + 重写 | `:core-config` + `:core-runtime` | 本地会话 secret 64 hex、权限 0600、只存 `persistent/manager`；写入前校验格式 |
| 首页/各 Activity（`MainActivity.kt`、`AstrBotHome.kt`、`NapCatActivity.kt`、`DesktopActivity.kt`、`ExtensionsActivity.kt`、`MessagePlatformActivity.kt` 等） | 重写 | `:feature-*` + `:core-design` | 单 Activity + 类型安全导航；卡片状态与文案沿用验收口径（扫码接管文案、版本组合、好友风险提示） |
| 本地化 `AppLanguage.kt`/`AppText` 与 `res/values*` | 规格复用 + 重写资源 | `:core-design` / `:app` | 保留中英双语与语言切换语义；字符串可批量提取，但 `AppText` 的 context 懒加载方式简化 |
| 诊断/环境检查/日志页（`DiagnosticsRepository.kt`、`EnvironmentChecks.kt`、`UpstreamLogRetention.kt`） | 重写（精简） | `:feature-settings` + `:core-runtime` | 保留「导出诊断包」与日志保留；去掉与旧备份/更新强耦合部分 |
| 备份/更新族：`BackupRepository.kt`、`PortableBackupRepository.kt`、`UpdateRepository.kt`、`OnlineUpdateRepository.kt`、`ManagerApkRepository.kt`、`ManagerUpdateActivity.kt` | 重写（Phase 4 最小集） | `:feature-settings` | v1 只做「手动检查版本 + 旧版导出包导入」；自动更新/回滚/在线渠道下拉移出 v1（见 README 待定项 5） |
| `Ssh*`、`TerminalEngine.kt`、`Harness*`、`Cpolar*`、`UserTask*`、`DeviceBridge*`/`Shizuku*`/`BackgroundAccessibilityService.kt` | 丢弃（v1） | — | 非主链路，且带来大量权限/审核与内存成本；需要时按插件模块重新评估 |
| 构建签名（`signing/debug.keystore`）与 `app/build.gradle.kts` 签名段 | 丢弃 | 新仓库新配置 | 旧 debug keystore 已入库视为公开密钥，绝不沿用；新工程使用独立签名（§5） |
| 许可/来源说明：`assets/napcat/{LICENSE,SOURCE.txt}`、`ThirdPartyNoticesActivity` | 复用并扩展 | `:app` + `runtime-assets/` | 保留 AGPL-3.0 与 NapCat 许可文本；新增第三方清单（provider 镜像说明等） |

## 3. 阶段划分（Phase 0–4）

> 量级标注为「人日」数量级，非承诺；每阶段结束必须产出可复现证据，未验证项标 `UNVERIFIED`。

### Phase 0：PoC 与决策（~5–10 人日）

交付物：
- PoC 报告 `docs/poc/phase0-results.md`（含每条 PoC 的步骤、设备、结果、未决项）。
- 新签名 keystore 与 CI 注入方式确定（不入库）。
- 新包名/版本策略/仓库策略定稿。

退出标准（全部通过或明确降级方案）：
1. 新 applicationId 与旧版同机并存、互不干扰（安装、启动、数据目录隔离）。
2. PRoot 在新包名下可启动 guest shell 并执行 `uname -m`；验证 16KB 页对齐（如设备支持）。
3. 目标 Android 版本（12/14/15）前台服务 + 长任务可行，退后台不死（按 OEM 给出引导页方案）。
4. 旧版便携导出包可被新包读取（至少能解析 manifest 并列出 AstrBot data 范围）；确认是否必须支持导入。
5. 新签名 APK 可在测试机安装并在应用商店/内部分发渠道通过校验（若需要）。

### Phase 1：骨架 + 运行时内核（~15–25 人日）

交付物：
- 多模块 Gradle 工程与依赖规则（`:app`、`:core-*`、`:feature-*` 最小空页）。
- `:core-runtime`：`RuntimeFacade`、状态机、`ProcessSupervisor`、`PortAllocator`、`HealthProbe`、`RotatingLog`、`SecretRedactor`、`StorageLayout`。
- 资产安装器：rootfs bststrap 释放与校验、Desktop 安装（Xvfb+fluxbox+x11vnc+websockify）、AstrBot 启动与 dashboard 探活。
- 单测：状态机转移表、退避/超时、脱敏、原子写、配置 schema 校验。

退出标准：
- 真机：冷启动 → 初始化 → AstrBot `Running`（6185 可访问）→ 杀进程后自动恢复（符合退避）；Stop 后 8s 内退出且无残留进程。
- 状态机单测覆盖率（分支）≥ 90%；所有脚本错误映射为 `Failure` 且 UI 可读。

### Phase 2：NapCat + QQ 扫码接管 + 桌面（~15–25 人日）

交付物：
- `NapCatAdapter`：NapCat 包释放校验、注入/还原、`OneBot 3001/6199` 配置、AstrBot `aiocqhttp` 平台写入。
- `DesktopAdapter` 与 QR 页面（noVNC WebView 或原生 WebView 宿主）；`TakeOverQq` 一键编排。
- QQ 安装链路（内置/本地/镜像 SHA 校验、ar/md5sums、失败 rc=65 单行原因、手动选 deb 兜底）。
- 自动好友插件安装与开关（默认开、显式 false 保留）。

退出标准：
- 真机：全新环境点「QQ 扫码接管」→ 装 QQ → 启动桌面/二维码 → 扫码登录 → NapCat 状态显示 UIN、3001/6199 监听、AstrBot 平台在线。
- 两个 QQ deb 版本（3.2.36-55539、3.2.32-51802）安装成功；篡改/截断/注入包被拒且不出现堆栈。
- 断网、端口被占、QQ 未装等失败场景均给出可读原因与下一步动作。

### Phase 3：完整 UI / 预置 / 迁移导入（~20–30 人日）

交付物：
- 全部 feature 页面与 `core-design` 组件；中英文案；错误/空态/加载态统一。
- 预置系统（provider 合并+删除台账+读回确认、模板补丁、人设插件、自动好友）与设置页开关。
- 旧版导出包导入（SAF）：校验 → 允许列表导入 → 冲突与版本策略；以及「不导入、直接重建」引导。
- 诊断导出、日志页、存储用量。

退出标准：
- 验收矩阵 §6 中阶段 3 相关项全部 PASS（真机），未过项明确记录与计划。
- 预置在重启/升级/删除/损坏台账四种场景行为与 10068 规格一致（新增 fixture 全部通过）。

### Phase 4：加固与发布（~10–20 人日）

交付物：
- 安全收敛复核（exported、明文 HTTP 仅回环、密钥存储、debuggable=false、日志脱敏）。
- 内存/启动基线（三阶段 PSS/RSS 3 次中位数）与回归对比表。
- 最小更新机制（手动检查/下载/安装）或明确「不做」；发布签名与 CI 产物校验（SHA-256、证书指纹）。
- 文档：用户指南、迁移说明、许可与第三方声明、故障排查。

退出标准：
- 7 天真机长稳（无崩溃、无持续内存增长、日志/存储不爆）。
- 全量验收矩阵 PASS；发布 checklist 签署；未验证项清零或标注原因。

## 4. 数据迁移：新包名读不到旧 App 数据怎么办

**硬事实**：Android 每个 applicationId 是独立 Linux 用户与独立私有目录；旧版 `allowBackup=false`，新包名无法读 `/data/data/<旧包名>/`，`adb backup` 也不可用。因此只有以下三条路：

| 方案 | 做法 | 保留内容 | 代价/限制 | 结论 |
| --- | --- | --- | --- | --- |
| A. 重装重建（默认） | 新 App 正常初始化：自动预置 → 装 QQ → 扫码 → WebUI 填 provider key | 全部重新生成；8 个人设/预置 provider 自动出现；自定义 provider/人设需重填 | 约 5–10 分钟；需重新扫码登录 QQ | **默认路径**，必须做到顺滑、有引导 |
| B. 旧版导出 → 新包导入 | 先用旧版（10068 已有便携备份导出，导出 `persistent/`，SAF 保存）导出 zip 到用户可选位置；新包在「设置 → 迁移」用 SAF 选择该 zip 导入 | AstrBot `data/`（`cmd_config.json`、`data_v4.db` 人设/会话、插件配置）、`persistent/manager` 中允许的配置；**不含** QQ 登录会话（旧版导出即不含）与 rootfs/QQ 程序 | 旧导出格式需按规格实现只读解析器与校验；AstrBot/插件版本需匹配；导入后仍需重新扫码登录 QQ | **推荐作为 Phase 3 可选项**（R3 待拍板是否必须 v1 支持） |
| C. 共享目录/ADB/root 拷贝 | 旧版把数据写到 `/sdcard/Download` 或用户手动搬运；`adb shell run-as` 仅 debug 包可用；Shizuku/root 非基线 | 同 B | 依赖调试环境，不可作为普通用户路径 | 仅作为测试/排障手段，不面向用户 |

导入器规则（B 方案）：
- 只接受白名单路径：`astrbot/data/{cmd_config.json,data_v4.db,config/*.json,plugins/*/}`、`manager/` 下允许文件（`astrbot-local-session.json` 不导入，重新生成）；拒绝符号链接与路径穿越；总大小上限 2 GiB（与旧便携包一致）。
- 版本检查：旧包 manifest 中的 AstrBot 版本必须等于新包内置版本（或读取后给出「版本不一致，仅导入 provider 配置」的降级）；SQLite 导入前做 `PRAGMA integrity_check`。
- 合并策略：`cmd_config.json` 保留用户已有的 provider 与平台配置，不覆盖；预置台账合并（旧 `applied*` 与删除记录保留）；插件配置文件缺失才补默认；冲突时优先用户值班并备份 `.migrated-backup`。
- 导入必须先停 AstrBot/停止桌面临时进程；失败整体回滚到导入前快照（`migration/rollback.zip`）。
- 导入后 UI 显示「已导入哪些、未导入哪些、还需要做什么（重新扫码登录 QQ）」。

## 5. 签名、versionCode、包名与仓库策略

| 项 | 决策（建议） | 说明 |
| --- | --- | --- |
| applicationId | `io.astrbot.android.v2`（待定，R1） | 必须与旧版 `io.astrbot.android`（及 `.napcatdebug`）不同，实现并存；不共用 FileProvider authority（`${applicationId}.exports`） |
| 签名 | **新建**正式 keystore（RSA 3072 或 EC P-256，有效期 ≥25 年），配置文件不写入仓库；CI 通过环境变量/密钥管理注入 | 旧 debug keystore 已在仓库公开（R2），绝不复用；debug 构建使用单独 debug key，且同样不入库（放本地 `~/.android` 或受控路径），并**固定**避免出现 10059→10060 的签名漂移事故 |
| versionCode | 独立序列：`20000` 起（versionName `2.0.0`）；与旧版 10xxx 无冲突但不同签名也不能覆盖 | 规则：每次发布 +1，CI 自动写入；PR 预检拒绝回退 |
| versionName | `2.x.y`；关于页显示新版本与旧版并行说明 | — |
| 分发 | 新仓库（建议 `astrbot-android-ng`），旧仓库冻结为维护/回退；或同仓库新分支 + 独立 applicationId | 需拍板（R8）；无论哪种，旧 Release 不删除、不覆盖 |
| 资产与依赖 | AstrBot 使用固定 tag（4.29.3 或明确升级版本）；NapCat 固定 4.18.41 包与 SHA；QQ 不打包，仅下载校验；rootfs 资产通过受控构建缓存提供并校验 SHA | 与旧版相同策略；许可证通知随包 |
| 更新机制 | v1 仅「手动检查最新版本 + 打开下载链接」；不做静默自更新 | 降低风险与审核成本（R9） |

## 6. 验收矩阵与真机测试

> 真机测试至少覆盖：一台 Android 12–13、一台 Android 14–15（ARM64，推荐含 16KB 页设备各一，如可得）。每项标记 PASS/FAIL/UNVERIFIED，并附截图或日志路径。

| ID | 验收项 | 阶段 | 判定标准（真机） |
| --- | --- | --- | --- |
| A01 | 并存安装 | P0 | 同机同时存在旧版与新包名；各自启动、互不杀进程、互不共享数据 |
| A02 | 冷启动到首页 | P1 | 冷启动 ≤ 5s（中端机量级参考），首页展示运行概览，无崩溃/ANR |
| A03 | 初始化环境 | P1 | 一键初始化完成 rootfs + desktop 释放；校验失败可重试/可回滚 |
| A04 | 服务启停 | P1 | AstrBot 启动 ≤ 300s 内进入 Running；停止 8s 内退出；无残留进程/端口 |
| A05 | 崩溃恢复 | P1 | 杀 AstrBot/NapCat 进程后按退避自动拉起；连续 4 次失败停止重试并提示 |
| A06 | QQ 安装校验 | P2 | 3.2.36/3.2.32 安装成功；改 1 字节/截断/注入成员/缺 md5sums 均被拒且单行原因、无堆栈 |
| A07 | 扫码接管闭环 | P2 | 点「QQ 扫码接管」→ 自动装 QQ → 开桌面二维码 → 扫码登录 → UIN 与 3001/6199 监听 |
| A08 | 自动好友 | P2 | 默认开；另一账号发好友申请自动通过；关掉后不再通过；群邀请不处理；日志无异常堆栈 |
| A09 | AstrBot 平台 | P2 | WebUI 平台列表 `aiocqhttp`/NapCat 在线；群/私聊消息能触发 AstrBot 回复 |
| A10 | 预置 provider | P3 | 4 源 13 模型出现且 `enable=false`；填 key 启用后可用；删除后重启不复活；运行中触发初始化不被覆盖 |
| A11 | 品牌下拉补丁 | P3 | 「新建模型提供商」有 4 个中文条目；坏补丁回滚后 AstrBot 仍能启动；升级覆盖 `default.py` 后自动重打 |
| A12 | 人设 | P3 | 8 个人设存在、默认可爱；改 prompt 后重启不被覆盖；删掉后不复活；旧恢复日志不会删预置人设 |
| A13 | 数据迁移 | P3 | 默认重建路径 ≤ 10 分钟完成；导出包导入后 AstrBot 配置/人设/预置保留，QQ 提示重新扫码；失败可整体回滚 |
| A14 | 安全 | P4 | `exported` 组件最小化；仅回环允许明文；日志与导出包无 token/密码/二维码原文明文；debuggable=false |
| A15 | 内存/启动基线 | P4 | 三阶段 App PSS / Python / Xvfb / x11vnc / websockify / QQ RSS 3 次中位数，与基线对比无回归（阈值待 Phase 4 定） |
| A16 | 长稳与更新 | P4 | 7 天无崩溃、无 OOM、日志不超限；版本检查可用或明确不做 |

真机执行脚本化建议：沿用 `measure-memory.py` 的三阶段采集；错误注入（坏 deb、坏 `cmd_config.json`、被删台账、断网、端口占用）做成手工清单逐项记录。
