#!/usr/bin/env python3
"""Device-side memory measurement for AstrBot-NapCat-Android (3 runs x 3 phases, medians).

Requires a connected device with the app installed. Nothing here modifies app data; it only
reads dumpsys meminfo and /proc for the app uid. Run:

    python3 /workspace/tests/measure-memory.py --package io.astrbot.android.napcatdebug --label before

Phases:
  cold_home      app process started, home screen visible
  astrbot_ready  AstrBot dashboard port (6185) listening for 10s
  napcat_ready   NapCat OneBot port (3001) and noVNC (6081) listening for 10s

Output: JSON on stdout and optionally --out FILE.
"""
import argparse
import json
import re
import statistics
import subprocess
import sys
import time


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


def listening(ports) -> dict:
    """Reads /proc/net/tcp{,6} on the device and returns {port: listening}."""
    found = {}
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            text = adb("shell", "cat", table)
        except RuntimeError:
            continue
        for line in text.splitlines()[1:]:
            fields = line.split()
            if len(fields) < 4 or fields[3] != "0A":  # 0A = LISTEN
                continue
            try:
                port = int(fields[1].split(":")[1], 16)
            except (IndexError, ValueError):
                continue
            if port in ports:
                found[port] = True
    return {port: found.get(port, False) for port in ports}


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
    return result


def guest_processes(uid: int) -> dict:
    """RSS / PSS of every process owned by the app uid (PRoot guest processes included)."""
    text = adb("shell", "ps", "-A", "-o", "PID,USER,NAME")
    processes = {}
    for line in text.splitlines()[1:]:
        parts = line.split(None, 2)
        if len(parts) != 3:
            continue
        pid, user, name = parts
        if not pid.isdigit() or user not in (str(uid), f"u0_a{uid - 10000}"):
            continue
        if name.startswith("ps") or name.startswith("cat") or name.startswith("sh"):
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
            "name": name,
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
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--package", default="io.astrbot.android.napcatdebug")
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--out")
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
        phases = [sample(package, uid, "cold_home")]
        if wait_ports({6185}, timeout=180):
            phases.append(sample(package, uid, "astrbot_ready"))
        else:
            print("WARN: AstrBot port 6185 not detected", file=sys.stderr)
        if wait_ports({3001, 6081}, timeout=180):
            phases.append(sample(package, uid, "napcat_ready"))
        else:
            print("WARN: NapCat/noVNC ports not detected (scan and start the QQ takeover first)", file=sys.stderr)
        runs.append({"run": run, "phases": phases})

    def median(values):
        clean = [v for v in values if v is not None]
        return int(statistics.median(clean)) if clean else None

    summary = {}
    for phase in ("cold_home", "astrbot_ready", "napcat_ready"):
        entries = []
        for run in runs:
            for item in run["phases"]:
                if item["phase"] == phase:
                    entries.append(item)
        if not entries:
            summary[phase] = None
            continue
        names = sorted({p["name"] for e in entries for p in e["guest_processes"].values()})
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
            "samples": len(entries),
        }

    report = {"package": package, "runs": runs, "summary": summary}
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as stream:
            stream.write(text + "\n")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
