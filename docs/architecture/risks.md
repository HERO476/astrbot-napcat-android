# 未决问题与 PoC 清单（新应用重写）

> 所有 PoC 在 Phase 0 完成并落入 `docs/poc/`；没有 PoC 结果的结论一律视为未验证。

## 1. 未决问题（需要用户/团队拍板）

| ID | 问题 | 备选 | 建议 | 影响面 |
| --- | --- | --- | --- | --- |
| Q1 | 新 applicationId 取什么 | `io.astrbot.android.v2` / `com.astrbot.android` / 其它 | `io.astrbot.android.v2` | 包名一旦发布不可改，影响签名、商店、迁移说明 |
| Q2 | 签名 keystore 由谁生成、谁保管、是否走 Play App Signing / 内部分发平台 | 团队自管 / 平台托管 | 新生成 RSA 3072 或 EC P-256，私钥不入仓库，CI 注入；debug key 单独且固定 | 旧 debug key 已公开，绝不复用；影响所有升级链 |
| Q3 | 旧数据是否必须支持导入 | 只支持重建 / 支持旧版导出包导入 | 默认重建；导入作为 Phase 3 可选项 | 决定 Phase 3 工作量与旧版是否需要暂停更新 |
| Q4 | 旧版 QQ 登录能否迁移 | 只能重新扫码 / 尝试迁移 QQ 配置目录 | 重新扫码（旧版导出也明确不含 QQ 登录会话） | 影响迁移体验文案 |
| Q5 | v1 功能边界 | 仅主链路（AstrBot/QQ/NapCat/桌面/预置/人设/自动好友）/ 追加 SSH/Terminal/Harness 等 | 仅主链路，其余移出 | 直接影响模块数、权限与审核风险 |
| Q6 | 更新机制 | 手动检查版本 / 静默自更新 / 不做 | v1 只做手动检查 + 打开下载页 | 权限 `REQUEST_INSTALL_PACKAGES` 与审核 |
| Q7 | 第三方镜像源（`Rodert/qq-versions`）的合规口径 | 保留 + SHA 固定 / 仅官方源 + 本地 deb 兜底 | Phase 0 复核条款；保留 SHA 固定并标注来源 | 法务/再分发风险 |
| Q8 | 仓库策略 | 新仓库 / 同仓库新分支 / 同仓库新模块 | 新仓库（旧仓库冻结）或明确分支策略 | CI、Release、Issue 归属 |

## 2. 风险登记与 PoC 清单

| ID | 风险 / 未决问题 | 当前假设 | 若不成立的后果 | PoC（Phase 0 必须做） | 通过标准 | 等级 |
| --- | --- | --- | --- | --- | --- | --- |
| R1 | applicationId 与旧版并存 | 同机可同时安装旧/新两个 applicationId | 无法并存、FileProvider 冲突、桌面图标/默认打开冲突 | 用占位新 applicationId 出最小 APK，与 10068 同机安装、同时启动、各自 FGS 与通知 | 两者同时存活 ≥10 分钟，无互杀/崩 | 高 |
| R2 | 签名主体与 keystore 管理 | 新建 keystore 可长期使用；旧 debug key 不复用 | 升级链断裂（重演 10059→10060 事故）；密钥泄露 | 生成新 keystore，走一次「debug 构建 → release 构建 → 覆盖安装」全链，确认证书指纹一致且不入库 | 两次构建证书一致；仓库无 keystore | 高 |
| R3 | 旧数据迁移 | 新版读不到旧私有目录，只能重建或经 SAF 导入旧导出包 | 用户升级后丢配置/人设；重装成本高导致流失 | 用旧版 10068 导出便携包（SAF），在新包名 PoC App 中用 SAF 读取并解析 manifest，校验白名单/大小/签名 | 能列出并校验 AstrBot data 范围；全程不申请存储权限；2 GiB 内稳定 | 高 |
| R4 | 后台存活 / 前台服务限制 | Android 12–15 上 FGS（specialUse 或同类）+ 通知 + 电池优化白名单引导可维持长期运行 | 服务被杀、扫码后掉线、OEM 清理 | 三台设备（Android 12/14/15，含一个国产 OEM）熄屏 30 分钟 + 切后台 30 分钟，检查 AstrBot/NapCat 端口与进程 | 30 分钟保持在线；掉线后可自动恢复；录屏/日志留证 | 高 |
| R5 | Android 版本限制 | minSdk 26，目标测试 12–15；FGS 类型声明、通知权限、精确闹钟等无额外阻碍 | 高版本无法启动 FGS / 无法安装 | 在 Android 12、14、15 实机安装并完成一次初始化 + AstrBot 启动；检查 `dumpsys activity services` 的 FGS 状态与 logcat 拒绝信息 | 三版本均无 FGS/权限异常；Android 15 上 16KB 页设备可运行（若可得） | 高 |
| R6 | PRoot 稳定性与新系统兼容 | 旧 PRoot 二进制可在新包名、新 Android 版本运行；16KB 页设备可能不兼容现有 .so | 启动即崩 / 无法执行 guest | ① 现有 PRoot 库在 Android 12/14/15 跑 `uname -m`、python 版本；② 检查 `.so` 的 `LOAD` 对齐（16KB 要求）；③ 连续 200 次启停与并发子进程压力 | 三版本均可启动并完成 AstrBot venv 导入；16KB 页结论明确（通过/需重编/限制设备） | 高 |
| R7 | 许可证与再分发 | 新外壳不改变上游许可；AstrBot AGPL、NapCat 原许可、QQ 不打包；镜像源条款可接受 | 发布被投诉/下架 | 整理 LICENSE/NOTICE 清单；确认 NapCat zip 原样分发；复核 QQ 下载源条款；检查新代码中无 NapCat 源码拷贝 | 法务/产品书面确认；包内许可文件齐全 | 高 |
| R8 | 仓库与发布流程 | 新仓库/新分支可独立发版；旧 Release 保留 | 发布混乱、无法回退 | 建空仓库 + CI 跑通一次带签名的 bundled 构建 + 校验 SHA/证书；旧仓库只读化演练 | CI 产出可校验 APK；旧版仍可下载 | 中 |
| R9 | 更新机制 | v1 手动检查即可；不静默下载安装 | 用户无法获知新版本；或引入安全面 | 做一个「检查版本 JSON → 显示版本 → 打开下载页」最小闭环 PoC（或确认不做） | 决策记录 + 最小实现无崩溃 | 中 |
| R10 | 配置与预置竞态（旧版已知问题） | 新状态机保证预置写盘只在 AstrBot 停止态执行，且读回确认后记台账 | 预置永久丢失 / 覆盖用户删除 | 单测 + fixture：运行中触发 `ApplyPresets` → `deferred`；写入后读回失败不记台账；台账损坏 `.bak` 恢复；用户删条目重启不复活 | 4 类场景测试全过 | 中 |
| R11 | `default.py` 模板补丁随 AstrBot 升级失效或写坏 | 补丁脚本对 `Assign/AnnAssign/**kwargs` 安全、失败回滚、`applied-unverified` 重验 | Dashboard 打不开 / 品牌条目丢失 | 用 AstrBot 4.29.3 真实 `default.py` + 三种 fixture 跑补丁与运行时导入校验；模拟升级覆盖 | 导入成功且 4 键为 dict；坏补丁回滚后 AstrBot 正常启动 | 中 |
| R12 | 存储不足与低端机 | 1 GiB 可用空间可完成 QQ 安装；中低端机可跑 AstrBot+NapCat | 安装失败/被杀 | 记录 rootfs+desktop+napcat+QQ 实际占用；在 4 GB 内存机型上跑三阶段内存采样（PSS/RSS 3 次中位数） | 给出内存/存储预算与设备门槛；不出现 OOM 重启 | 中 |
| R13 | 用户误以为接管 Android 版 QQ | 文案明确「二维码来自 PRoot 内 Linux QQ」 | 投诉/困惑 | 首页与迁移文档复核文案；验收用例 A07 检查 | 文案一致、无夸大 | 低 |
| R14 | 弹窗/权限引导触达 | 通知权限、电池优化、后台自启引导可被用户完成 | 服务被系统限制 | 在 OEM 机型走一遍权限引导 | 引导后 30 分钟后台存活（配合 R4） | 中 |

## 3. 已从旧版继承的「已知坑」（新实现必须避免）

1. 签名漂移：Gradle 缓存/home 清理后自动生成新 debug keystore → 必须使用受控固定路径 + 指纹校验步骤。
2. 预置写入与运行中的 AstrBot 竞态 → 新状态机用 `deferred:astrbot-running` + 读回确认 + 台账仅记确认项。
3. 台账损坏静默当空 → 必须 `.corrupt` 保留 + `.bak` 恢复 + 无法恢复时只追加。
4. 模板补丁尾逗号导致 `**` 运算报错 → 已固化 fixture（plain/AnnAssign/**EXTRA）。
5. 自动好友插件适配器未就绪时锁死 → 定时重试而非一次性 `_installed=True`。
6. QQ deb 校验：同尺寸不同摘要必须拒、ar 阶段拒绝截断/追加、md5sums 校验、失败 rc=65 单行原因。
7. 插件释放覆盖用户改动 → 安装清单（哈希）判断，冲突保留用户文件并写 `.new`。
8. 人设恢复日志可能误删同名预置人设 → 涉及旧数据迁移时禁止导入 `operations/persona.json`。

## 4. PoC 执行记录模板

```text
PoC-ID: R?
设备/系统: 型号 / Android 版本 / 内核页大小 / 是否 arm64
步骤:
  1. ...
结果: PASS / FAIL / PARTIAL
证据: 日志路径 / 截图 / 命令输出摘要
遗留问题:
```

## 5. 风险等级与退出条件

- 任一「高」等级 PoC FAIL 且无降级方案 → **停止进入 Phase 1**，先由产品/架构决策。
- 「中」等级可在 Phase 1–3 期间闭环，但必须在 Phase 4 前清零或在发布说明中明确接受。
- 「低」等级随 UI/文案验收处理。
