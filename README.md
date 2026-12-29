<div align="center">
  <img src="./docs/images/logo.png" alt="伴星" width="120" />
  <h1>伴星</h1>
  <p><strong>简体中文</strong> | <a href="./docs/README.en.md">English</a></p>
  <p><strong>在 Android 手机 / 平板上免 Root 运行 AstrBot + NapCat + Linux QQ，用真实 QQ 小号做 AI 好友机器人。</strong></p>
  <p>单个 APK · 一键部署 · 本地运行 · 不依赖电脑</p>
  <p>
    <img src="https://img.shields.io/badge/Kotlin-2.1.20-7F52FF?style=for-the-badge&amp;logo=kotlin&amp;logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/Jetpack_Compose-Native_UI-4285F4?style=for-the-badge&amp;logo=jetpackcompose&amp;logoColor=white" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/PRoot-No_Root-E95420?style=for-the-badge&amp;logo=ubuntu&amp;logoColor=white" alt="PRoot · 免 Root" />
  </p>
  <p>
    <a href="https://github.com/HERO476/astrbot-napcat-android/releases/tag/v1.0.36"><img src="https://img.shields.io/badge/Version-1.0.36-3867FF?style=flat-square" alt="Version 1.0.36" /></a>
    <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square&amp;logo=android&amp;logoColor=white" alt="Android 8.0 and above" />
    <img src="https://img.shields.io/badge/Architecture-ARM64-64748B?style=flat-square" alt="ARM64" />
    <img src="https://img.shields.io/badge/Package-io.github.hero476.astrbot-111827?style=flat-square" alt="Package io.github.hero476.astrbot" />
    <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-18A978?style=flat-square" alt="MIT License" /></a>
    <a href="https://github.com/HERO476"><img src="https://img.shields.io/badge/Author-HERO476-111827?style=flat-square&amp;logo=github" alt="HERO476" /></a>
    <a href="https://github.com/HERO476/astrbot-napcat-android/stargazers"><img src="https://img.shields.io/github/stars/HERO476/astrbot-napcat-android?style=flat-square&amp;logo=github&amp;label=Stars" alt="GitHub Stars" /></a>
    <a href="https://github.com/HERO476/astrbot-napcat-android/releases"><img src="https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2FHERO476%2Fastrbot-napcat-android%2Fbadges%2Fapk-downloads.json&amp;style=flat-square&amp;logo=android&amp;logoColor=white" alt="所有公开版本的 APK 累计下载量" title="统计全部公开 Release 的 .apk 附件，不含源码与校验文件" /></a>
  </p>
  <p>
    <a href="https://github.com/HERO476/astrbot-napcat-android/releases">下载 APK</a> ·
    <a href="#界面预览">界面预览</a> ·
    <a href="#项目架构">项目架构</a> ·
    <a href="#开始使用">开始使用</a> ·
    <a href="./docs/使用指南.md">使用指南</a> ·
    <a href="./docs/构建指南.md">源码构建</a> ·
    <a href="./docs/CHANGELOG.md">更新记录</a>
  </p>
</div>

## 项目简介

**伴星** 是运行在 Android arm64 手机 / 平板上的本地 AI 好友机器人应用。它在手机本地通过 PRoot 运行 AstrBot、NapCat 与 Linux QQ，用真实 QQ 小号登录，通过 OneBot v11 连接 AstrBot，无需 Root，也不依赖电脑；安装单个 APK 即可一键部署并开始聊天。

- **一键部署与接管**：内置运行环境，自动准备 AstrBot 4.29.3、NapCat 4.18.41（arm64 重建包）与 Linux QQ；首页提供「一键准备运行环境」「QQ 扫码接管」，自动写入 OneBot 配置并启动二维码桌面。首次初始化需要一定时间和存储空间，请预留足够可用空间。
- **扫码登录**：登录二维码在 App 内展示，也可通过内置 noVNC 桌面（本机 `127.0.0.1:6081`）查看；请用**另一台手机或电脑**扫描二维码，并在登录小号的手机 QQ 上确认。
- **聊天能力**：图片理解、视频抽帧理解、群聊自动参与、22 个预置人格与口语化聊天风格；好友私聊与群聊使用分开的设置页，支持按会话或批量设置人格、模型、冷却与每小时上限。
- **稳定与保护**：运行看门狗每 60 秒检查 AstrBot 事件循环与 OneBot 连接，异常时自动重启并显示恢复原因；账号保护默认保守档；支持导出脱敏诊断包。
- **可靠更新**：1.0.31 起支持应用内增量更新（补丁约 5MB）；下载支持多源回退、断点续传与 SHA-256 校验，校验失败不会安装。

当前正式版为 **1.0.36**（versionCode 136），包名 `io.github.hero476.astrbot`。安装包、更新说明与校验值请从 [v1.0.36 Release](https://github.com/HERO476/astrbot-napcat-android/releases/tag/v1.0.36) 获取。

> **本机端口**：AstrBot Dashboard `6185`、OneBot 正向 WS `3001`、AstrBot 反向 WS `6199`、noVNC 二维码桌面 `6081`，默认仅监听本机。

> **版本与升级**：1.0.36 为当前正式版。debug 并存版不能覆盖正式版；正常升级请保留数据覆盖安装，不要先卸载，以免丢失 AstrBot 数据、人格配置与 QQ 登录态。

### 关于 QQ 小号、NapCat 与 Linux QQ

伴星面向**真实 QQ 小号**的 AI 好友机器人场景：Linux QQ 负责登录与桌面二维码，NapCat 4.18.41 注入后提供 OneBot v11 接口（正向 WS `3001`），AstrBot 通过 `ws://127.0.0.1:6199/ws` 收发消息。请使用 QQ 小号并遵守平台规则；账号保护默认保守档，可限制主动群聊频率、夜间静默与媒体发送。

- QQ 更新或覆盖安装后，NapCat 注入可能失效，可在「QQ 接管」页重新初始化并注入；AstrBot 数据、AI 配置与人格会保留，但可能需要重新扫码登录 QQ。
- Linux QQ 在首次接管时自动下载并校验，若遇到 404、下载失败或校验不通过，可重试、切换网络，或在页面选择本地安装包回退。
- 第三方组件遵循各自许可与分发条款；本项目不提供法律定论，详见 [NOTICE](docs/legal/NOTICE) 与 [第三方声明](docs/legal/THIRD_PARTY_NOTICES.md)。

## 界面预览

以下截图展示应用的主要界面结构（部分截图来自较早版本，具体布局与文案以当前 1.0.36 版本为准）。

<table width="100%" align="center">
  <tr>
    <td align="center" width="25%">
      <img src="./docs/images/home.webp" alt="首页：服务状态、启停与资源占用" width="240" />
      <p align="center"><strong>首页 · 服务与资源</strong></p>
    </td>
    <td align="center" width="25%">
      <img src="./docs/images/tasks.webp" alt="任务：独立运行、状态与日志" width="240" />
      <p align="center"><strong>任务 · 独立运行与日志</strong></p>
    </td>
    <td align="center" width="25%">
      <img src="./docs/images/websites.webp" alt="网页：常用网址与内置浏览器" width="240" />
      <p align="center"><strong>网页 · 快捷访问</strong></p>
    </td>
    <td align="center" width="25%">
      <img src="./docs/images/settings.webp" alt="设置：运行与权限、数据与维护、通用分类" width="240" />
      <p align="center"><strong>设置 · 分类管理</strong></p>
    </td>
  </tr>
  <tr>
    <td align="center" width="25%">
      <img src="./docs/images/extensions.webp" alt="扩展：桌面应用、远程连接和 AI 工作台" width="240" />
      <p align="center"><strong>扩展 · 按需安装</strong></p>
    </td>
    <td align="center" width="25%">
      <img src="./docs/images/permissions.webp" alt="权限：Shizuku 授权、后台子进程统计和息屏白名单" width="240" />
      <p align="center"><strong>权限 · 状态与统计</strong></p>
    </td>
    <td align="center" width="25%">
      <img src="./docs/images/astrbot-webui.webp" alt="应用内的 AstrBot 管理后台" width="240" />
      <p align="center"><strong>AstrBot · 内置后台</strong></p>
    </td>
    <td align="center" width="25%">
      <img src="./docs/images/qq-official.webp" alt="应用内的 QQ 机器人配置页面" width="240" />
      <p align="center"><strong>QQ · 机器人配置</strong></p>
    </td>
  </tr>
</table>

## 功能特性

| 功能 | 说明 |
| --- | --- |
| 一键部署 | 首页「一键准备运行环境」初始化 PRoot 环境并准备运行时；AstrBot、NapCat、Linux QQ 均在手机本地运行，无需 Root 与电脑 |
| QQ 扫码接管 | 自动下载并校验 Linux QQ、释放 NapCat、写入 OneBot 配置并启动二维码桌面；登录二维码在 App 内展示，也支持通过 noVNC 打开桌面查看 |
| AstrBot 管理 | 首页启停、重启与后台入口，显示组件版本、实际监听状态及 App 版本；内置后台预填初始凭据，支持固定缩放与外部浏览器 |
| AI 模型 | 编辑模型、API Key 与图片能力（支持 / 不支持 / 未声明三态），自动测试连通性；模型配置与密钥脱敏展示 |
| 图片理解 | 私聊、群聊 @ 机器人和群聊只发图场景的图片都会交给模型；模型明确不支持图片时给出提示，不静默忽略 |
| 视频理解 | 接收视频后在本机抽帧并交给模型理解；超过 50MB 的视频拒绝并清理，文件解析失败时给出明确提示 |
| 群聊自动参与 | 结合上下文判断是否接话；判断失败、超时或解析异常时默认沉默，不主动发起话题、问候或续聊 |
| 人格与聊天风格 | 22 个预置人格，支持自定义、恢复默认与设为默认；口语化聊天风格，记忆按会话隔离 |
| 私聊 / 群聊设置 | 「好友私聊」「群聊」分开的设置页，支持按会话或批量设置人格、模型、会话开关、回复冷却与每小时上限 |
| 账号保护 | 默认保守档：群聊主动频率上限、夜间静默、冷场暂停、过滤二维码与媒体发送、异常冷却提示 |
| 运行看门狗 | 每 60 秒检查 AstrBot 事件循环与 OneBot 连接；异常时自动重启并记录恢复原因，Doze / 冻结后自动重置基线 |
| 诊断与日志 | 查看 AstrBot / NapCat / QQ 日志；导出脱敏诊断包，包含日志、观察快照、OneBot 状态与设备信息 |
| 增量更新 | 1.0.31 起支持应用内增量更新（补丁约 5MB）；多源回退、断点续传与 SHA-256 校验，校验失败不会安装 |
| 备份与恢复 | 本机快照与便携 ZIP 导入导出，可选 QQ 会话；导出自动清除 API Key，导入前校验，失败不覆盖现有数据 |
| 桌面与端口 | 内置轻量桌面与 noVNC 二维码桌面（本机 `6081`）；首页与设置显示 AstrBot `6185`、OneBot `3001`、反向 WS `6199` 的实际状态 |
| 常用网页与局域网 | 保存常用网址在内置浏览器访问；AstrBot 后台可按需开放局域网访问，显示可复制地址并保留后台鉴权 |
| 通用任务与终端 | 自定义 Ubuntu 程序的运行目录与启动命令，支持独立启停、日志与退出码；内置终端支持多会话与常用快捷键 |
| 扩展与权限 | 按需使用 SSH、cpolar、DeepSeek Harness；提供 Shizuku 离线安装入口、后台子进程统计与息屏白名单引导 |
| 中英文界面 | 支持跟随系统、简体中文与 English，覆盖管理界面、通知与操作提示 |
| 后台引导 | 提供通知、电池优化、后台无限制、自启动权限及任务锁定入口，可选择在最近任务中隐藏 |

设置与会话管理采用分类标题与分组卡片，小屏或大字号下可滚动。首页聚合运行环境、QQ 扫码接管、AI 提供商、人格与检查更新；聊天与会话配置在「好友私聊」「群聊」两个入口分开管理。凭据页可重置忘记的后台密码或口令；诊断包与日志导出按脱敏规则处理，不包含明文 API Key。

## 项目架构

原生 App 管理界面与前台任务负责启动和监控组件；AstrBot、NapCat 与 Linux QQ 均在本机 PRoot 环境中运行：Linux QQ 登录真实 QQ 小号，NapCat 注入后提供 OneBot v11（正向 `3001`、反向 `6199`），AstrBot 调用用户配置的模型并通过内置 WebUI（`6185`）管理，桌面与二维码由 noVNC（`6081`）呈现。

<p align="center">
  <a href="./docs/images/architecture.webp"><img src="./docs/images/architecture.webp" alt="项目架构：原生 App 管理本机 PRoot 环境中的 AstrBot、NapCat 与 Linux QQ，通过 OneBot v11 连接模型 API" width="1280" /></a>
</p>

> 架构图为早期示意，具体组件与端口连接以本页文字说明为准。

## 开始使用

1. 从 [v1.0.36 Release](https://github.com/HERO476/astrbot-napcat-android/releases/tag/v1.0.36) 下载完整 APK，核对同页 `SHA256SUMS` 后，在 Android 8.0+ ARM64 手机或平板上安装；首次打开按首页提示完成「一键准备运行环境」，需要一定时间和存储空间，请保持网络可用并预留足够空间。
2. 点击「QQ 扫码接管」，应用会自动下载并校验 Linux QQ、释放 NapCat、写入 OneBot 配置并启动二维码桌面；失败可重试或选择本地安装包。
3. 点击「打开二维码」，用**另一台手机或电脑**扫描 App 内展示的 QQ 登录二维码，并在登录小号的手机 QQ 上确认；二维码约 2 分钟过期，过期可点「刷新二维码」。
4. 在「AI 模型」中配置模型与 API Key，在「人格」中选择或自定义人格；用好友私聊发一条消息、在群里 @ 机器人测试回复，确认私聊与群聊设置生效。
5. 按首页或「设置 → 后台运行」的引导开启通知、电池优化白名单与自启动，避免后台被系统清理；需要排查问题时导出诊断包。

完整包内置运行环境与组件；Linux QQ 在首次接管时下载并校验。模型调用与在线更新需要网络；API Key 仅保存在本机并按脱敏规则处理。更多操作见[使用指南](docs/使用指南.md)。

### 设备与空间

- Android 8.0 / API 26 及以上，ARM64 架构，无需手机 Root。
- 完整包包含 Ubuntu、AstrBot 和离线桌面资源；Linux QQ 从腾讯官网按需下载。安装后还需为运行环境、用户数据和备份预留空间，最终体积以新版本附件为准。
- 环境准备空间不足时显示预估提醒，可选择“仍然继续”；实际可写空间耗尽仍会导致操作失败。
- 运行占用随插件、模型调用及 QQ 状态变化；首页显示实际应用内存，不预分配虚拟机内存。
- 持续运行需要按手机系统设置后台权限。可选开启无障碍后台辅助及默认关闭的开机恢复服务，详见[后台运行](docs/使用指南.md#后台运行)。

cpolar 在“设置 → 扩展组件”中单独下载安装，客户端不打入 APK。登录官方 WebUI 后自动保存令牌，可管理 SSH 和 AstrBot 默认隧道；隧道目标服务需在 App 中启动，服务能力以 cpolar 账号套餐为准。

## 源码构建

使用 JDK 17、Android SDK 35、NDK 和 Python 3.11+。编译应用源码：

```powershell
./gradlew.bat :core:compileKotlin :app:compileBootstrapReleaseKotlin
```

完整 APK 需要另外准备运行镜像、原生资源和许可输入，大型资源与本机配置不进入 Git。准备好输入和长期签名后，Windows 双击根目录 `build.bat`，其他系统执行 `python3 -B tools/build_release.py`，即可完成正式构建、签名和校验。默认输出到 `dist/`，具体步骤见[构建指南](docs/构建指南.md)。

长期密钥及密码位于 Git 已忽略的 `.local/signing/`，后续版本持续复用；首次创建与备份方法见[一键构建正式包](docs/构建指南.md#一键构建正式包)。

## 更新

「设置 → 检查更新」管理应用安装包：默认每天自动检查一次（可在设置中关闭），发现新版后可选择应用内下载校验安装。1.0.31 起支持增量更新（补丁约 5MB），下载支持多源回退、断点续传与 SHA-256 校验；校验失败不会安装，需要时回退完整包。安装前请确认 Android 安装未知应用权限，安装由系统确认。

组件保留独立检查与更新入口；更新失败可回退。更新记录见 [docs/CHANGELOG.md](docs/CHANGELOG.md)。

## 交流与反馈

<p align="center">
  <a href="https://qm.qq.com/q/fS2CdoBQB2"><img src="./docs/images/qq-community.svg" alt="加入 QQ 交流群" width="220" /></a>
</p>

欢迎加入 QQ 交流群，交流 App 使用、AstrBot 配置、人设分享和功能建议。也可以通过 [GitHub Issues](https://github.com/HERO476/astrbot-napcat-android/issues) 反馈问题，便于跟进和检索。

## 文档

- [使用指南](docs/使用指南.md)：机器人接入、终端、任务、人设、网页、权限、扩展、备份和旧版迁移。
- [构建指南](docs/构建指南.md)：开发环境、运行资源和 APK 构建。
- [更新与分发](docs/更新与分发.md)：应用签名、更新通道和 GitHub 发布。
- [发行材料](docs/发行材料.md)：第三方许可、依赖清单和源码伴随包。
- [更新记录](docs/CHANGELOG.md) · [参与开发](.github/CONTRIBUTING.md) · [提交规则](.github/GIT_COMMIT_RULES.md)。

## 开源协议与致谢

本项目原创代码采用 [MIT License](LICENSE)，**Copyright © 2026 [HERO476](https://github.com/HERO476)**。使用或分发时请保留版权声明和许可文本。

感谢 [AstrBot](https://github.com/AstrBotDevs/AstrBot)、[PRoot](https://github.com/proot-me/proot)、Ubuntu、Termux 及相关开源项目。第三方组件遵循各自的许可与分发条款，详见 [NOTICE](docs/legal/NOTICE) 和 [第三方声明](docs/legal/THIRD_PARTY_NOTICES.md)。

## Star History

<div align="center">
  <a href="https://www.star-history.com/?repos=HERO476%2Fastrbot-napcat-android&amp;type=date&amp;legend=top-left">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=HERO476/astrbot-napcat-android&amp;type=date&amp;theme=dark&amp;legend=top-left" />
      <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=HERO476/astrbot-napcat-android&amp;type=date&amp;legend=top-left" />
      <img src="https://api.star-history.com/chart?repos=HERO476/astrbot-napcat-android&amp;type=date&amp;legend=top-left" alt="伴星 Star History" width="680" />
    </picture>
  </a>
</div>
