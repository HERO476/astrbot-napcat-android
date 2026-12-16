# AstrBot 随身版 · Phase 0 README

- 应用名：**AstrBot 随身版**
- applicationId：**`io.github.hero476.astrbot`**（与旧版 `io.astrbot.android.napcatdebug` / 10068 不同，可同机并存）
- versionCode：`1`，versionName：`0.1.0-phase0`
- 构建类型：debug（临时新签名，非正式发布签名）
- 工程目录：仓库根目录（未改动旧版仓库）

## 1. 已实现

### 1.1 多模块工程骨架

按 `docs/architecture/architecture.md` 建立独立 Gradle/Compose 工程，模块与依赖方向：

| 模块 | 依赖 | 说明 |
| --- | --- | --- |
| `:app` | 全部模块 | 唯一组装入口：`MobileApp` 持有 `Phase0Runtime`，`MainActivity` 挂载首页 |
| `:core-model` | 无 | `RuntimeState`、`RuntimeEvent`、`RuntimeSnapshot`、`RuntimeStateMachine`、`RuntimeCommand`、`DeviceInfo` |
| `:core-logging` | 无 | `LogStore`（StateFlow 环形缓冲）、`RotatingLog`、`SecretRedactor` |
| `:core-storage` | `:core-model` | `StorageLayout`（应用私有目录布局）、`AtomicFiles`（临时文件 + fsync + rename） |
| `:core-config` | `:core-model`、`:core-storage` | `AppConfig` + `ConfigStore`（JSON、`.bak`、损坏隔离 `.corrupt-*`） |
| `:core-runtime` | `:core-model`、`:core-storage`、`:core-config`、`:core-logging` | `RuntimeFacade`、`Phase0Runtime`、`RuntimeEngine`、`ProotGuestLauncher`、`RootfsInstaller`、`DeviceProbe` |
| `:core-design` | 无 | Compose 主题与通用组件（`SectionCard`、`StatusPill`、`ActionButton`、`InfoRow`、`LogPanel`） |
| `:feature-home` | `:core-model`、`:core-runtime`、`:core-logging`、`:core-design` | Phase 0 状态页 |
| `:feature-qq` / `:feature-astrbot` / `:feature-desktop` / `:feature-settings` | `:core-model`、`:core-runtime`、`:core-design` | 仅占位页面，互不依赖 |

依赖检查结果：feature 模块之间 0 依赖；整个工程依赖图无环（已用脚本遍历各模块 `build.gradle.kts` 验证）。`:core-runtime` 不依赖 Compose/Activity。

### 1.2 最小 PRoot 运行时

- **原生库**（`app/src/main/jniLibs/arm64-v8a/`，复用旧仓库二进制，全部 arm64，无转译层）：
  `libproot.so`、`libproot-loader.so`、`libproot-loader32.so`、`libtalloc.so`、`libprocess-runner.so`、`libandroid-shmem.so`。
- **最小 rootfs**：`runtime-assets/rootfs/phase0-rootfs.tar`（3,450,880 bytes，SHA-256 `f1e76f65959239da962566ddac62f34d1a2ac33223e06f92664bc304fbe8406a`），从旧版 `ubuntu.tar.bin` 中只抽取 PoC 必需文件：
  - `sh -> dash`、`cat`、`env`、`id`、`ls`、`sleep`、`uname`
  - `ld-linux-aarch64.so.1`、`libc.so.6`、`libselinux.so.1`、`libpcre2-8.so.0.11.2`（含符号链接）
  - 空目录 `root/ tmp/ proc/ sys/ dev/ var/tmp/`
  - 解压后约 3.39 MB，远小于旧版 783 MB 运行时。
- **启动路径**：`RuntimeEngine` → `RootfsInstaller.ensureInstalled()`（校验 manifest SHA-256、解压到 staging、原子替换、写 marker）→ `ProotGuestLauncher.launch(script)`。
  命令格式沿用旧版 `BootstrapRuntime`：`libprocess-runner.so libproot.so --kill-on-exit --link2symlink -0 -r <rootfs> -b /dev -b /proc -b /sys -w /root /usr/bin/env -i ... /bin/sh -c <script>`；`LD_LIBRARY_PATH`、`PROOT_LOADER`、`PROOT_LOADER_32`、`PROOT_TMP_DIR` 同旧版。
- **测试脚本**（在 PRoot guest 内执行）：
  ```sh
  echo PHASE0_PROOT_START
  uname -a
  id
  cat /etc/os-release
  echo PHASE0_PROOT_READY
  while true; do sleep 30; done
  ```
  检测到 `PHASE0_PROOT_READY` 行后状态机 `Starting → Running`。
- **状态机**（`:core-model`，纯函数、单写者）：`Stopped / Starting / Running / Failed / Stopping`。
  - 正常链路：`Stopped --StartRequested--> Starting --Started--> Running --StopRequested--> Stopping --Exited--> Stopped`
  - 失败分支：启动准备失败 / PRoot 启动异常 / 启动阶段提前退出 / 启动超时（默认 30s）/ Running 非预期退出 / 停止超时（默认 3s，强杀后进入 Failed）。
  - `Failed` 可直接重新 `StartRequested`，或 `Reset` 回 `Stopped`。
  - 支持 Starting 期间取消：`StopRequested` 立即进入 `Stopping`，进程启动前被取消也会收敛到 `Stopped`。
- **监督/超时/取消/日志接口**：
  - `GuestProcess`（`output: Flow<String>`、`awaitExit()`、`terminate()`、`kill()`）与 `GuestLauncher`；`RuntimeEngine` 负责等待就绪、超时、强杀、输出日志。
  - `LogStore` 提供 `StateFlow<List<LogLine>>`，容量 400 行，写盘到 `files/logs/phase0/runtime.log`（256 KiB × 2 归档），写盘前经过 `SecretRedactor`。
  - `ConfigStore` 持久化 `lastKnownState` / `lastRunAtMillis`（`files/manager/config.json` + `.bak`）。
- **设备信息**：`DeviceProbe` 读取 `Build.SUPPORTED_ABIS`、`Build.VERSION.RELEASE`、`Build.VERSION.SDK_INT`、`Os.sysconf(_SC_PAGESIZE)`；读取失败时显示“未知（无法读取）”，不阻塞。
- **首页（Phase 0 状态页）**：状态胶囊 + 状态名、失败原因、退出码；启动/停止/取消/重置按钮；设备信息卡片；PRoot 输出卡片（最近 200 条）。

### 1.3 单测

`./gradlew test` 全部通过（debug/release 两个变体均执行）：

- `:core-model`：8 个状态机用例（正常链路、启动失败、运行中异常退出、预期退出、启动阶段退出、Starting 取消、停止超时、非法转移拒绝）。
- `:core-logging`：3 个用例（脱敏、普通输出不误伤、环形缓冲容量与序号）。
- `:core-runtime`：8 个 `RuntimeEngine` 用例，使用假 `GuestLauncher/GuestProcess` 覆盖完整状态链路、提前退出失败、rootfs 准备失败、启动超时、停止超时强杀、Starting 期间取消、运行中异常退出、Stopped 状态拒绝 Stop/Reset。

## 2. 构建结果（可复现）

环境：

- JDK：17.0.21.1
- Android SDK：platform `android-35`，build-tools `35.0.0`
- Gradle：8.11.1（wrapper），AGP 8.9.1，Kotlin 2.1.20，Compose BOM 2025.04.01
- compileSdk 35 / targetSdk 35 / minSdk 26，仅 `arm64-v8a`

构建命令：

```bash
# 在仓库根目录执行，需 JDK 17 与 Android SDK（android-35 / build-tools 35.0.0）
JAVA_HOME=<JDK 17 路径> ANDROID_HOME=<Android SDK 路径> \
./gradlew :app:assembleDebug test --console=plain
```

结果：`BUILD SUCCESSFUL`。

产物：

- 路径：`app/build/outputs/apk/debug/app-debug.apk`
- 大小：`13,209,558 bytes`（约 12.60 MiB）
- SHA-256：`1467df8d15273bfd65e0a9c0a934cbb6b69d411e751e803be6e43fdfbca1ede0`
- APK 内 arm64 原生库：`libandroid-shmem.so`、`libprocess-runner.so`、`libproot-loader.so`、`libproot-loader32.so`、`libproot.so`、`libtalloc.so`（另含 Compose 自带 `libandroidx.graphics.path.so`）
- APK 内资产：`assets/rootfs/manifest.json`、`assets/rootfs/phase0-rootfs.tar`
- 签名：v2 签名校验通过（`apksigner verify`）
  - 新临时 debug keystore：本地生成于 `signing/phase0-debug.keystore`（不随源码分发；PKCS12，别名 `astrbot-phase0`，口令 `android`）
  - 证书 DN：`CN=AstrBot Mobile Phase0, OU=Phase0, O=HERO476, L=Phase0, ST=Phase0, C=CN`
  - 证书 SHA-256：`540fd117bf009b5da3085cc4b1cf40384dcd99c8dcfb2e1db387283f820d171d`
  - 证书 SHA-1：`c6bf162b93a6a24737f3eb9122ac693b8fe62ee5`
  - 旧版 debug 证书 SHA-256（仅作对照，未复用）：`C0:DA:36:9F:A3:EC:71:CF:94:91:BF:2F:2E:47:6C:FB:30:A7:36:4F:68:13:DA:3A:5B:21:B2:76:A7:5C:58:52`

> 该 keystore 仅为 Phase 0 临时 debug 签名；`.gitignore` 已忽略 `signing/*.keystore`，不要提交或用于发布。正式 keystore 留待发布前生成并接入 CI 密钥注入。

## 3. 未实现 / 明确超出 Phase 0 范围

- 未接入 AstrBot、NapCat、QQ、桌面/noVNC、提供商预置、人设、自动好友、便携导出包导入。
- 未实现 `RuntimeForegroundService`、通知、电池优化/OEM 保活引导（后台存活 PoC 仅验证当前最小进程行为，不承诺熄屏长时存活）。
- 未实现整体编排 `OverallPhase`、`Degraded`/`Crashed`、自动退避重启、端口分配/健康探测、多服务管理。
- 未实现完整 Ubuntu rootfs（当前只有 PoC 最小 rootfs）。
- 未实现正式签名、release 混淆/签名配置、CI、GitHub 发布、飞书通知。
- 无应用图标（使用系统默认图标）；无导航/多页面跳转（占位页仅编译存在，未挂导航）。
- `RuntimeSnapshot.rootfsReady` 字段已预留但 Phase 0 暂未填充。

## 4. 安装步骤

```bash
# 1) 确认旧版 10068 已安装（可选，用于并存验证）
adb shell dumpsys package io.astrbot.android.napcatdebug | grep -E "versionCode|versionName"

# 2) 安装新包（无需卸载旧版；applicationId 与签名均不同）
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 3) 核对安装结果
adb shell dumpsys package io.github.hero476.astrbot | grep -E "versionCode|versionName|primaryCpuAbi"

# 4) 启动
adb shell am start -n io.github.hero476.astrbot/.MainActivity
```

## 5. Phase 0 PoC 与真机验收清单

> 沙箱环境没有 Android 真机/模拟器，以下真机项全部为 **UNVERIFIED**，需用户在真机执行并记录实际结果；不要将本节当作已验证结论。

### 5.1 已由构建/单测/主机侧静态检查覆盖（VERIFIED）

- [x] `BUILD SUCCESSFUL`（`:app:assembleDebug` + `test`）。
- [x] APK 元数据：package `io.github.hero476.astrbot`、versionCode 1、minSdk 26、targetSdk 35、`native-code: arm64-v8a`。
- [x] APK 签名验证通过，证书指纹与旧版不同。
- [x] APK 内含 6 个 PRoot 原生库与最小 rootfs tar（asset 路径 `rootfs/phase0-rootfs.tar`）。
- [x] 状态机与 `RuntimeEngine` 的 Stopped→Starting→Running→Stopping→Stopped 及失败分支（提前退出、准备失败、启动超时、停止超时、Starting 取消、运行中异常退出）通过 JVM 单测。
- [x] 模块依赖无环，feature 之间无依赖。
- [x] 主机侧 ELF 静态检查：`libproot.so`、`libproot-loader.so`、`libprocess-runner.so`、`libtalloc.so`、`libandroid-shmem.so` 的 PT_LOAD 对齐为 `0x4000`（16 KB）（仅静态观察，不等于真机 16 KB 页验证通过）。

### 5.2 真机 PoC（全部 UNVERIFIED）

| 编号 | 项目 | 操作步骤 | 通过标准 | 状态 |
| --- | --- | --- | --- | --- |
| P0-1 | 与旧版 10068 并存 | 同一设备保留旧包 10068，执行 `adb install -r` 安装新 APK；分别启动两个 App | 两个包同时安装成功；桌面图标独立；互不覆盖数据；各自启动不崩 | UNVERIFIED |
| P0-2 | PRoot 命令回显 | 打开新 App，点「启动测试运行时」，观察运行状态与 PRoot 输出卡片 | 状态走 `Stopped → Starting → Running`；输出包含 `PHASE0_PROOT_START`、`uname` 行、`uid=0(root)`、`/etc/os-release` 内容、`PHASE0_PROOT_READY` | UNVERIFIED |
| P0-3 | 正常停止链路 | 在 Running 状态点「停止」 | 状态走 `Running → Stopping → Stopped`，退出码 0，输出目录重启后可再次启动 | UNVERIFIED |
| P0-4 | 取消启动分支 | 点启动后立刻点「取消启动」（或在 rootfs 首次解压瞬间） | 不崩溃；最终收敛到 `Stopped` 且可再次启动（若发生在超时之后则可点「重置状态」回 `Stopped`） | UNVERIFIED |
| P0-5 | 再次启动 / 重复启停稳定性 | 连续启停 10–20 次（记录是否出现残留 proot 进程） | 每次都能进入 Running 并干净退出；`adb shell ps -A \| grep -E 'proot\|process-runner'` 无残留（无 root 时仅能看本应用进程，可用 `run-as` 查看） | UNVERIFIED |
| P0-6 | 切后台存活 | Running 后按 Home 切后台 5–10 分钟，再回到 App | UI 仍显示 Running；若回到 App 状态变 FAILED/STOPPED，记录存活时长与 OEM/系统日志（Phase 0 未做 FGS，预期切后台或锁屏可能被系统回收，属已知限制） | UNVERIFIED |
| P0-7 | Android 12 / 14 / 15 兼容 | 在 Android 12、14、15 真机各安装并执行 P0-2、P0-3 | 三个版本均可安装、启动 PRoot、正常停止，无权限拒绝/崩溃 | UNVERIFIED |
| P0-8 | 16 KB 页设备 | 在 `getconf PAGE_SIZE` 为 16384 的 Android 15+ 设备上打开首页并执行 P0-2 | 首页“内存页大小”显示 `16384 B (16 KB) · 16KB 页设备`；PRoot 可启动并输出 `PHASE0_PROOT_READY`；无 linker/段对齐错误 | UNVERIFIED |
| P0-9 | 后台与服务限制（后续 Phase 准备） | 记录目标机型 FGS/通知/电池优化行为；本阶段无 FGS，不作为 Phase 0 阻塞项 | 形成机型与 OEM 保活方案输入（供 Phase 2 前实现） | UNVERIFIED |

补充取证命令：

```bash
# 实时看应用/系统对 PRoot 的拒绝信息
adb logcat -c && adb logcat | grep -Ei "hero476|proot|linker|avc|denied"

# 查看应用私有目录（debug 包可 run-as）
adb shell run-as io.github.hero476.astrbot ls -la files/runtime-data files/logs/phase0 files/manager
adb shell run-as io.github.hero476.astrbot cat files/manager/config.json

# 查看已安装版本与签名摘要（与本文对比）
adb shell dumpsys package io.github.hero476.astrbot | grep -E "versionCode|versionName|apkSigningVersion|primaryCpuAbi"
```

## 6. 已知偏差与风险

1. **rootfs 资产改为未压缩 `.tar`**：AGP 在合并 assets 时会剥离 `.gz` 后缀并解压，导致 `assets/rootfs/phase0-rootfs.tar.gz` 在 APK 内变成 `phase0-rootfs.tar`、SHA-256 与压缩包不一致。因此 Phase 0 改为直接打包未压缩 tar（3,450,880 bytes），manifest 的 `sha256`/`sizeBytes` 对应 tar 本体，代码直接以 `TarArchiveInputStream` 解压；APK zip 会继续压缩该资产，最终 APK 仅 12.60 MiB。
2. **无前台服务 / 保活**：Phase 0 按最小范围实现，切后台/熄屏长时存活大概率不满足正式产品要求，需后续阶段补 `RuntimeForegroundService` + 通知 + OEM 引导；P0-6 仅作现状记录。
3. **rootfs 为裁剪版**：仅含 dash 与 6 个 coreutils 及运行所需动态库，不能运行 AstrBot/NapCat/QQ；Phase 1+ 需替换完整 rootfs 安装器。
4. **状态机为 Phase 0 子集**：仅实现对单一测试进程的 `Stopped/Starting/Running/Failed/Stopping`，未实现架构文档中的 `Degraded/Crashed/OverallPhase`、退避、端口与健康探测。
5. **`libproot-loader32.so` 为 32 位 ARM ELF**：原样复用旧资产（ARM64 主流程不加载它）；如后续确认无用可移除，不影响当前运行。
6. **临时 debug keystore 在工作区**：仅用于 Phase 0 验证；`.gitignore` 已排除，不得发布或作为正式签名。
7. **真实设备 PoC 未执行**：并存、后台存活、Android 12–15、16 KB 页真机表现均为 **UNVERIFIED**，需按第 5 节清单实测。
