# AstrBot Android 重写：架构与迁移方案（一页结论）

> 状态：方案文档，未编写代码、未修改现有 `旧版仓库`、未构建 APK。工期均为**量级**，不是承诺。

## 结论

- 采用 **单 Activity + 多模块 Gradle 工程**：`:app` 只做壳与导航，`:core-*` 放运行时/存储/配置/设计系统，`:feature-*` 放页面能力，依赖单向（feature → core，app → feature）。
- **运行时内核不换**：PRoot + Ubuntu rootfs + AstrBot（Python）+ NapCat（作为 QQ 的 Electron 主进程注入）+ Linux QQ，全部保持 arm64 原生。
- **重写的是控制面**：运行时编排（状态机 + 监督 + 端口 + 健康探测）、配置/密钥/迁移层、Compose UI、以及构建/签名/包名。
- **新包名 + 新签名**与旧版并存，不可覆盖旧版；旧版数据默认**重建**，可选通过**旧版导出的便携包（SAF 选择）导入**——新包名读不到旧 App 私有目录是 Android 的硬边界，方案里正面处理（见 `migration-plan.md` §4）。
- 旧版里的 QQ 安装校验、NapCat 注入、预置/人设/自动好友：**以「规格 + 验收用例」迁移**，不照搬 Kotlin 代码；能复用的 guest 脚本/工具逐个标注理由（见 `migration-plan.md` §2）。
- 明确**丢弃**的范围：SSH、Terminal、Harness、Cpolar、UserTask、DeviceBridge/Shizuku/Accessibility、复杂更新/备份中心 → v1 不做，保留为后续独立模块。

## 推荐架构（一句话版）

```
Compose UI (feature-*) ──▶ RuntimeFacade (core-runtime 对外唯一入口)
                               ├─ RuntimeStateMachine（单写者，命令串行化）
                               ├─ ProcessSupervisor（PRoot 进程生命周期/超时/退避）
                               ├─ PortAllocator + HealthProbe（TCP/HTTP/WS）
                               ├─ ServiceAdapters：AstrBot / NapCat+QQ / Desktop
                               └─ AssetStore + ConfigStore + SecretStore + Logger
```

详见 `architecture.md`；图见 `diagrams/`。

## 阶段（量级，非承诺）

| 阶段 | 内容 | 量级 |
| --- | --- | --- |
| Phase 0 | PoC 与决策：新包名并存、签名主体、PRoot/16KB 页、后台存活、旧数据导出导入 | ~5–10 人日 |
| Phase 1 | 工程骨架 + 运行时内核（PRoot 启动、状态机、监督、日志、单服务启动） | ~15–25 人日 |
| Phase 2 | NapCat + QQ 扫码接管 + 桌面/noVNC + 自动好友 | ~15–25 人日 |
| Phase 3 | 完整 UI / 设置 / 预置（provider、人设）/ 迁移导入 / 诊断 | ~20–30 人日 |
| Phase 4 | 加固：更新机制、性能/内存基线、安全收敛、发布签名与文档 | ~10–20 人日 |

合计量级约 **65–110 人日**（不含后续扩展功能）。每阶段交付物、退出标准、验收矩阵见 `migration-plan.md`。

## 需要拍板的事项

1. **新 applicationId**：建议 `io.astrbot.android.v2`（终值由产品/发布渠道确认，见 `risks.md` R1）。
2. **新签名主体**：必须新建 keystore（旧 debug keystore 已入库视为泄露，绝不复用）；发布用正式 keystore 由谁持有/托管（R2）。
3. **旧数据默认策略**：默认「重装重建（重新装 QQ、重新扫码）」还是「必须支持旧版导出包导入」；若必须导入，旧版需提供导出入口（R3）。
4. **v1 功能边界**：是否确认 SSH / Terminal / Harness / Cpolar / 设备桥 / 自动更新 / 备份中心全部移出 v1（建议是）。
5. **更新机制**：v1 只做手动检查 + 下载 APK 安装，还是先不做（建议先不做自动更新，仅做版本提示）。
6. **许可与再分发**：NapCat 包与 Linux QQ 镜像链接的合规口径沿用之前审计结论，发布前法务复核（R7）。

## 关键文档

- `architecture.md`：模块、依赖方向、接口、状态机、监督/端口/健康/日志/配置/密钥/权限/导航/错误降级
- `migration-plan.md`：旧→新映射表、Phase 0–4、退出标准、验收矩阵、数据迁移、签名与仓库策略
- `risks.md`：未决问题与 PoC 清单
- `diagrams/`：`architecture.mmd`、`state-machine.mmd`、`overall-state.mmd`、`migration-roadmap.mmd`
