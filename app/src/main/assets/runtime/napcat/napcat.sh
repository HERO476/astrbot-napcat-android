#!/bin/bash
# Starts the Linux QQ client that carries NapCat in its Electron main process.
# This is the App-managed equivalent of the verified manual start step:
#   Xvfb (desktop) -> Linux QQ -> loadNapCat.js -> OneBot on 127.0.0.1:3001
# The App injects loadNapCat.js into the QQ it installed itself; no separate
# QQ copy and no ptrace/LD_PRELOAD launcher is used.
set -eu

napcat_root=/manager/extensions/napcat
program="$napcat_root/program"
desktop_root=/manager/extensions/desktop
qq_binary="$desktop_root/qq/opt/QQ/qq"
compat="$desktop_root/guest-compat"

if ! test -f "$program/napcat.mjs"; then
    printf '%s\n' 'Import the NapCat package in the App first.' >&2
    exit 1
fi
if ! test -x "$qq_binary"; then
    printf '%s\n' 'Install Linux QQ from Settings > Extensions first.' >&2
    exit 1
fi
if ! test -x "$compat"; then
    printf '%s\n' 'Install the Ubuntu desktop extension first.' >&2
    exit 1
fi

if test -n "${ASTRBOT_DESKTOP_SESSION:-}"; then
    python3 "$desktop_root/processes.py" register qq --session "$ASTRBOT_DESKTOP_SESSION" --leader "$$"
fi

mkdir -p "$napcat_root/qq-home/.config" "$napcat_root/qq-home/.local/share" "$napcat_root/qq-home/.cache" \
    "$napcat_root/qq-runtime" "$program/config"
chmod 700 "$napcat_root/qq-runtime"

export DISPLAY=:20
export XAUTHORITY="$desktop_root/Xauthority"
if ! xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; then
    printf '%s\n' 'The Linux desktop is not running. Start it from NapCat settings and retry.' >&2
    exit 1
fi

# A known account restarts straight into the session instead of the QR page.
uin=""
if test -s "$napcat_root/qq-number"; then
    uin="$(tr -cd '0-9' < "$napcat_root/qq-number")"
fi
args=()
if test -n "$uin"; then
    args=(-q "$uin")
fi

cd "$program"
# Electron under Android PRoot needs the same GPU/workaround flags as the
# App's own QQ launcher; NapCat loads from resources/app/loadNapCat.js.
exec env HOME="$napcat_root/qq-home" \
    XDG_CONFIG_HOME="$napcat_root/qq-home/.config" \
    XDG_DATA_HOME="$napcat_root/qq-home/.local/share" \
    XDG_CACHE_HOME="$napcat_root/qq-home/.cache" \
    XDG_RUNTIME_DIR="$napcat_root/qq-runtime" \
    NAPCAT_WORKDIR="$program" \
    LANG=C.UTF-8 \
    dbus-run-session -- "$compat" -- "$qq_binary" \
    --no-sandbox --disable-gpu --disable-dev-shm-usage --in-process-gpu \
    --disable-gpu-compositing --disable-features=Vulkan ${args[@]+"${args[@]}"}
