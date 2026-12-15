AstrBot + NapCat 一键版（debug APK）

## 包信息
- 架构：arm64-v8a（仅 arm64 原生，无 x86_64 / 无转译层）
- 系统要求：Android 8.0 (API 26) 及以上
- 签名：debug 签名（仅供测试，不可用于正式分发/上架）
- 包名：`io.astrbot.android.napcatdebug`
- versionCode：`10054`
- 文件名：`AstrBot-NapCat-oneclick-debug-arm64-v8a.apk`
- 大小：784,439,517 B（约 748.1 MiB）
- SHA-256：`3875ae52a2cc0ea14a4224c4fdd3b4bca38364bfe364447907a27c04a71a8b69`

## 内容说明
- 内置 AstrBot 与 NapCat 运行环境，安装后可在手机本地启动，免 Root、不依赖电脑。
- NapCat 为 4.18.41 arm64 重建包。

## 许可与分发限制
- NapCat 采用 **Limited Redistribution License**。本包内 NapCat 为 arm64 重建产物，再分发须遵守该许可证条款；如需商用或修改分发，请先确认授权范围。
- **QQ 客户端不随包分发**，需用户自行从官方渠道安装并使用自己的账号。
- 本项目与腾讯、QQ、NapCat 官方无隶属关系。

## 校验方式
```bash
sha256sum AstrBot-NapCat-oneclick-debug-arm64-v8a.apk
# 期望：3875ae52a2cc0ea14a4224c4fdd3b4bca38364bfe364447907a27c04a71a8b69
```

## 已知限制
- debug 签名包可能触发系统"未知来源"提示，且不同构建之间无法覆盖升级。
- 仅覆盖 arm64-v8a 设备。
