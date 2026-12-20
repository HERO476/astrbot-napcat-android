#!/usr/bin/env python3
"""Device-side memory measurement for AstrBot-NapCat-Android.

Read-only: samples `dumpsys meminfo <package>` and `/proc/<pid>` for the app UID.
Run:

    python3 /workspace/tests/measure-memory.py --package io.github.hero476.astrbot --label before

Default package is the release id `io.github.hero476.astrbot`; pass
`--package io.astrbot.android.napcatdebug` for debug builds.

Phases:
  cold_home      force-stop + MainActivity home. NOTE: MainActivity.onStart reconciles desired_*
                 services, so cold_home is marked `contaminated` if 6185/3001/6081 is already listening.
  astrbot_ready  AstrBot dashboard port (6185) listening for 10s
  napcat_ready   NapCat OneBot port (3001) and noVNC (6081) listening for 10s
Optional with `--include-ui-phases`:
  qr_panel       opens DesktopWebUiActivity (QR panel, no noVNC WebView expected)
  desktop_view   requires `--desktop-tap X,Y` (tap 查看桌面) before sampling
"""
import argparse
import json
import re
import statistics
import subprocess
import sys
import time

DEFAULT_PACKAGE = "io.github.hero476.astrbot"
KNOWN_PORTS = (6185, 3001, 6081, 5920, 6099)


def adb(*args, timeout=30):
    done = subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout)
    if done.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {done.stderr.strip()}")
    return done.stdout


def device_uid(package: str) -> int:
    text = adb("shell", "dumpsys", "package", package)
    match = re.search(r"userId=(\d+)", text)
    if not match:
        raise RuntimeError("cannot read app userId; is the package installed?")
    return int(match.group(1))


def uid_names(uid: int):
    return {str(uid), f"u0_a{uid - 10000}"}


def listening(ports) -> dict:
    found = {}
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            text = adb("shell", "cat", table)
        except RuntimeError:
            continue
        for line in text.splitlines()[1:]:
            fields = line.split()
            if len(fields) < 4 or fields[3] != "0A":
                continue
            try:
                port = int(fields[1].split(":")[1], 16)
            except (IndexError, ValueError):
                continue
            if port in ports:
                found[port] = True
    return {port: found.get(port, False) for port in ports}


def basename(raw: str) -> str:
    value = (raw or "").strip().split()[0] if (raw or "").strip() else ""
    value = value.rsplit("/", 1)[-1]
    return value[:64] if value else "unknown"


def classify_process(raw_name: str, cmdline: str) -> str:
    text = f"{raw_name} {cmdline}".lower()
    name = basename(raw_name).lower()
    if "websockify" in text or "novnc" in text:
        return "websockify"
    if name == "xvfb" or "/xvfb" in text or " xvfb" in text:
        return "Xvfb"
    if "x11vnc" in text:
        return "x11vnc"
    if "fluxbox" in text:
        return "fluxbox"
    if "dbus" in text:
        return "dbus"
    if "napcat" in text or "loadnapcat" in text:
        return "qq-napcat"
    if name == "qq" or "/opt/qq/" in text or "linuxqq" in text:
        return "qq-direct"
    if "astrbot" in text or "launch_astrbot" in text:
        return "astrbot-python"
    if "proot" in text or "libprocess-runner" in text or "process-runner" in text:
        return "prive/loader"
    if "python" in text:
        return "python"
    return "other"


def app_meminfo(package: str) -> dict:
    text = adb("shell", "dumpsys", "meminfo", package, timeout=60)
    result = {}
    for key, pattern in (
        ("total_pss_kb", r"TOTAL PSS:\s+(\d+)"),
        ("total_rss_kb", r"TOTAL RSS:\s+(\d+)"),
        ("java_heap_kb", r"Java Heap:\s+(\d+)"),
        ("native_heap_kb", r"Native Heap:\s+(\d+)"),
        ("graphics_kb", r"Graphics:\s+(\d+)"),
    ):
        match = re.search(pattern, text)
        result[key] = int(match.group(1)) if match else None
    isolated = []
    sections = list(re.finditer(r"\*\* MEMINFO in pid (\d+) \[([^\]]+)\]\*\*", text))
    for index, match in enumerate(sections):
        end = sections[index + 1].start() if index + 1 < len(sections) else len(text)
        block = text[match.end():end]
        pss = re.search(r"TOTAL PSS:\s+(\d+)", block) or re.search(r"TOTAL:\s+(\d+)", block)
        isolated.append({
            "pid": int(match.group(1)),
            "process": match.group(2),
            "total_pss_kb": int(pss.group(1)) if pss else None,
            "webview_renderer": "webview" in match.group(2).lower() or "sandboxed" in match.group(2).lower(),
        })
    result["dumpsys_processes"] = isolated
    result["isolated_processes_included"] = bool(sections)
    result["isolated_note"] = (
        "parsed per-process sections from dumpsys meminfo; WebView renderer may use an isolated UID"
        if sections else "no per-process sections parsed; isolated WebView renderer not included"
    )
    return result


def guest_processes(uid: int) -> dict:
    """Same-UID guest processes with role/basename classification (never full cmdline)."""
    text = adb("shell", "ps", "-A", "-o", "PID,USER,NAME")
    processes = {}
    for line in text.splitlines()[1:]:
        parts = line.split(None, 2)
        if len(parts) != 3:
            continue
        pid, user, name = parts
        if not pid.isdigit() or user not in uid_names(uid):
            continue
        raw_cmdline = ""
        try:
            raw_cmdline = adb("shell", "cat", f"/proc/{pid}/cmdline").replace("\x00", " ").strip()
        except RuntimeError:
            pass
        display_name = basename(raw_cmdline.split(" ")[0] if raw_cmdline else name)
        role = classify_process(name, raw_cmdline)
        if display_name in ("ps", "cat", "sh") and role == "other":
            continue
        status = adb("shell", "cat", f"/proc/{pid}/status")
        rss = re.search(r"VmRSS:\s+(\d+)\s+kB", status)
        hwm = re.search(r"VmHWM:\s+(\d+)\s+kB", status)
        try:
            smaps = adb("shell", "cat", f"/proc/{pid}/smaps_rollup")
        except RuntimeError:
            smaps = ""
        pss = re.search(r"^Pss:\s+(\d+)\s+kB", smaps, re.MULTILINE)
        processes[pid] = {
            "name": display_name,
            "role": role,
            "rss_kb": int(rss.group(1)) if rss else None,
            "hwm_kb": int(hwm.group(1)) if hwm else None,
            "pss_kb": int(pss.group(1)) if pss else None,
        }
    return processes


def wait_ports(ports, timeout=180) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        if all(listening(ports).values()):
            time.sleep(10)
            return True
        time.sleep(3)
    return False


def sample(package, uid, phase) -> dict:
    return {
        "phase": phase,
        "time": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "app": app_meminfo(package),
        "guest_processes": guest_processes(uid),
        "ports": listening(KNOWN_PORTS),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--package", default=DEFAULT_PACKAGE)
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--out")
    parser.add_argument("--label", default="sample")
    parser.add_argument("--include-ui-phases", action="store_true")
    parser.add_argument("--desktop-tap", help="X,Y tap for 查看桌面; enables desktop_view phase")
    parser.add_argument("--ui-wait", type=float, default=8.0)
    args = parser.parse_args()

    devices = adb("devices").splitlines()[1:]
    online = [line.split()[0] for line in devices if line.strip().endswith("device")]
    if not online:
        print("ERROR: no adb device connected", file=sys.stderr)
        return 2

    package = args.package
    uid = device_uid(package)
    print(f"package={package} userId={uid}", file=sys.stderr)
    runs = []
    for run in range(1, args.runs + 1):
        print(f"--- run {run}/{args.runs}", file=sys.stderr)
        adb("shell", "am", "force-stop", package)
        adb("shell", "am", "start", "-W", "-n", f"{package}/.MainActivity")
        time.sleep(8)
        cold = sample(package, uid, "cold_home")
        cold_ports = cold["ports"]
        cold["cold_home_contaminated"] = any(cold_ports.get(port) for port in (6185, 3001, 6081))
        cold["cold_home_note"] = (
            "desired services were auto-reconciled by MainActivity.onStart; stop desired_* before baseline"
            if cold["cold_home_contaminated"] else "no AstrBot/NapCat/noVNC ports listening at cold_home"
        )
        phases = [cold]
        if wait_ports({6185}, timeout=180):
            phases.append(sample(package, uid, "astrbot_ready"))
        else:
            print("WARN: AstrBot port 6185 not detected", file=sys.stderr)
        if wait_ports({3001, 6081}, timeout=180):
            phases.append(sample(package, uid, "napcat_ready"))
        else:
            print("WARN: NapCat/noVNC ports not detected (scan and start the QQ takeover first)", file=sys.stderr)
        if args.include_ui_phases:
            adb("shell", "am", "start", "-W", "-n", f"{package}/.DesktopWebUiActivity")
            time.sleep(args.ui_wait)
            phases.append(sample(package, uid, "qr_panel"))
            if args.desktop_tap:
                try:
                    x, y = args.desktop_tap.split(",", 1)
                    adb("shell", "input", "tap", x.strip(), y.strip())
                except ValueError:
                    print("WARN: --desktop-tap must be X,Y", file=sys.stderr)
                time.sleep(args.ui_wait)
                phases.append(sample(package, uid, "desktop_view"))
        runs.append({"run": run, "phases": phases})

    def median(values):
        clean = [v for v in values if v is not None]
        return int(statistics.median(clean)) if clean else None

    summary = {}
    for phase in ("cold_home", "astrbot_ready", "napcat_ready", "qr_panel", "desktop_view"):
        entries = []
        for run in runs:
            for item in run["phases"]:
                if item["phase"] == phase:
                    entries.append(item)
        if not entries:
            summary[phase] = None
            continue
        names = sorted({p["name"] for e in entries for p in e["guest_processes"].values()})
        roles = sorted({p["role"] for e in entries for p in e["guest_processes"].values()})
        summary[phase] = {
            "app_pss_kb_median": median([e["app"]["total_pss_kb"] for e in entries]),
            "app_rss_kb_median": median([e["app"]["total_rss_kb"] for e in entries]),
            "java_heap_kb_median": median([e["app"]["java_heap_kb"] for e in entries]),
            "native_heap_kb_median": median([e["app"]["native_heap_kb"] for e in entries]),
            "graphics_kb_median": median([e["app"]["graphics_kb"] for e in entries]),
            "guest_rss_kb_median_by_name": {
                name: median([p["rss_kb"] for e in entries for p in e["guest_processes"].values() if p["name"] == name])
                for name in names
            },
            "guest_pss_kb_median_by_name": {
                name: median([p["pss_kb"] for e in entries for p in e["guest_processes"].values() if p["name"] == name])
                for name in names
            },
            "guest_pss_kb_median_by_role": {
                role: median([p["pss_kb"] for e in entries for p in e["guest_processes"].values() if p["role"] == role])
                for role in roles
            },
            "isolated_processes_present": any(e["app"].get("isolated_processes_included") for e in entries),
            "samples": len(entries),
        }

    report = {"label": args.label, "package": package, "runs": runs, "summary": summary}
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as stream:
            stream.write(text + "\n")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
