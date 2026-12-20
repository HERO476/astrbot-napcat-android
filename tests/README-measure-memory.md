# measure-memory.py 用法

真机内存测量脚本（只读）：通过 adb 读取 `dumpsys meminfo <包名>`、`/proc/<pid>/status`、
`/proc/<pid>/cmdline`、`/proc/<pid>/smaps_rollup`，不修改 App 任何数据。

## 前置

- 手机已开 USB 调试并连上电脑，`adb devices` 显示 `device`。
- 已安装目标 APK；默认包名为 release `io.github.hero476.astrbot`（debug 构建请传 `--package io.astrbot.android.napcatdebug`）。
- 先完成一次初始化与 QQ 扫码登录，AstrBot 与 NapCat 的「期望运行」状态保持开启。

## 运行

```bash
# 基线（当前 release 包名）
python3 measure-memory.py --out before.json --label before
# 覆盖安装新包后重复
python3 measure-memory.py --out after.json --label after
# 可选：二维码页 / 桌面 noVNC 阶段（需手动/坐标点击“查看桌面”）
python3 measure-memory.py --include-ui-phases --ui-wait 8 --desktop-tap 540,2100 --out after-ui.json
```

可选参数：

- `--package <包名>`：默认 `io.github.hero476.astrbot`。
- `--runs N`：默认 3。
- `--out <文件>`：同时把 JSON 写入文件（stdout 始终输出）。
- `--label <标签>`：写入报告，便于 before/after 对比。
- `--include-ui-phases`：额外打开二维码页采样 `qr_panel`；配合 `--desktop-tap X,Y` 采样 `desktop_view`。
- `--ui-wait <秒>`：UI 阶段等待时间（默认 8s）。

## 阶段与口径

| 阶段 | 判定 |
| --- | --- |
| `cold_home` | `am force-stop` 后冷启动到首页，稳定 8 秒；**注意** `MainActivity.onStart` 会因 `desired_*` 自动 reconcile，若 6185/3001/6081 已监听会标记 `cold_home_contaminated=true` 并写入 `cold_home_note`，纯首页基线应先关闭期望服务 |
| `astrbot_ready` | AstrBot 面板端口 6185 监听后再等 10 秒 |
| `napcat_ready` | NapCat OneBot 端口 3001 与 noVNC 端口 6081 监听后再等 10 秒 |
| `qr_panel` | 打开 `DesktopWebUiActivity` 仅二维码面板（不应创建 noVNC WebView） |
| `desktop_view` | 点击“查看桌面”后 noVNC 已加载的阶段 |

## 进程分类与隔离 WebView

- 同一 App uid 的访客进程按 `/proc/<pid>/cmdline` 的 basename 归类为：
  `astrbot-python`、`qq-napcat`、`qq-direct`、`Xvfb`、`fluxbox`、`x11vnc`、`websockify`、`prive/loader`、`dbus`、`python`、`other`。
  JSON 只输出 basename/role，不输出完整命令行。
- `dumpsys meminfo <package>` 的分进程段会解析到 `app.dumpsys_processes`（含 `webview_renderer` 标记）；
  WebView 渲染进程通常为隔离 UID，不混入 `guest_processes`，并在 `isolated_processes_included` / `isolated_note` 中显式说明是否解析到。

## 输出

`summary.<阶段>` 包含：

- App：`app_pss_kb_median`、`app_rss_kb_median`、`java_heap_kb_median`、`native_heap_kb_median`、`graphics_kb_median`
- 访客进程：`guest_rss_kb_median_by_name`、`guest_pss_kb_median_by_name`、`guest_pss_kb_median_by_role`
- `isolated_processes_present`：该阶段 dumpsys 是否包含分进程/隔离进程段

单位均为 KB，取多次运行的中位数；`runs` 字段保留每次原始采样以便核对。
