# measure-memory.py 用法

真机内存测量脚本（只读）：通过 adb 读取 `dumpsys meminfo <包名>`、`/proc/<pid>/status`、
`/proc/<pid>/smaps_rollup`，覆盖三个阶段，每阶段重复 3 次取中位数，不修改 App 任何数据。

## 前置

- 手机已开 USB 调试并连上电脑，`adb devices` 显示 `device`。
- 已安装目标 APK（debug 包名 `io.astrbot.android.napcatdebug`）。
- 先完成一次初始化与 QQ 扫码登录，AstrBot 与 NapCat 的「期望运行」状态保持开启。

## 运行

```bash
# 基线（10066/10067）
python3 measure-memory.py --out before.json
# 覆盖安装新包后重复
python3 measure-memory.py --out after.json
```

可选参数：

- `--package <包名>`：默认 `io.astrbot.android.napcatdebug`。
- `--runs N`：默认 3。
- `--out <文件>`：同时把 JSON 写入文件（stdout 始终输出）。

## 三个阶段

| 阶段 | 判定 |
| --- | --- |
| `cold_home` | `am force-stop` 后冷启动到首页，稳定 8 秒 |
| `astrbot_ready` | AstrBot 面板端口 6185 监听后再等 10 秒 |
| `napcat_ready` | NapCat OneBot 端口 3001 与 noVNC 端口 6081 监听后再等 10 秒 |

如果启动 App 后服务没有自动拉起，先按 App 勾选的「期望运行」把它们启动；脚本检测不到端口会打印
WARN 并在 summary 里留空，不会编造数据。

## 输出

`summary.<阶段>` 中包含：

- App：`app_pss_kb_median`、`app_rss_kb_median`、`java_heap_kb_median`、`native_heap_kb_median`、`graphics_kb_median`
- 访客进程（PRoot 内的 Python、Xvfb、x11vnc、websockify、QQ 等，按 App uid 过滤）：
  `guest_rss_kb_median_by_name`、`guest_pss_kb_median_by_name`

单位均为 KB，取 3 次运行的中位数；`runs` 字段保留每次的原始采样以便核对。
