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

# Android PRoot: NapCat's Electron utilityProcess/named-pipe path is unstable; run in-process
# by default (callers can override these environment values for troubleshooting).
export NAPCAT_DISABLE_MULTI_PROCESS="${NAPCAT_DISABLE_MULTI_PROCESS:-1}"
export NAPCAT_DISABLE_PIPE="${NAPCAT_DISABLE_PIPE:-1}"
export NAPCAT_ENABLE_VERBOSE_LOG="${NAPCAT_ENABLE_VERBOSE_LOG:-0}"
export LIBGL_ALWAYS_SOFTWARE="${LIBGL_ALWAYS_SOFTWARE:-1}"

# A known account restarts straight into the session instead of the QR page.
uin=""
if test -s "$napcat_root/qq-number"; then
    uin="$(tr -cd '0-9' < "$napcat_root/qq-number")"
fi
# Fallback: recover the saved account from NapCat's generated onebot11_<uin>.json if qq-number is absent.
if test -z "$uin"; then
    for config_file in "$program"/config/onebot11_*.json; do
        test -e "$config_file" || continue
        config_base="${config_file##*/onebot11_}"
        config_base="${config_base%.json}"
        config_uin="$(printf '%s' "$config_base" | tr -cd '0-9')"
        if test -n "$config_uin"; then uin="$config_uin"; fi
    done
fi
args=()
if test -n "$uin"; then
    args=(-q "$uin")
fi

cd "$program"
printf '[napcat.sh] starting QQ=%s DISPLAY=%s XAUTHORITY=%s NAPCAT_WORKDIR=%s NAPCAT_DISABLE_MULTI_PROCESS=%s NAPCAT_DISABLE_PIPE=%s\n' \
    "$qq_binary" "$DISPLAY" "$XAUTHORITY" "$program" "$NAPCAT_DISABLE_MULTI_PROCESS" "$NAPCAT_DISABLE_PIPE"
# Electron under Android PRoot needs the same GPU/workaround flags as the
# App's own QQ launcher; NapCat loads from resources/app/loadNapCat.js.
# NapCat.Shell is headless: its QR is written to $program/cache/qrcode.png and served by WebUI 6099.
exec env HOME="$napcat_root/qq-home" \
    XDG_CONFIG_HOME="$napcat_root/qq-home/.config" \
    XDG_DATA_HOME="$napcat_root/qq-home/.local/share" \
    XDG_CACHE_HOME="$napcat_root/qq-home/.cache" \
    XDG_RUNTIME_DIR="$napcat_root/qq-runtime" \
    NAPCAT_WORKDIR="$program" \
    NAPCAT_DISABLE_MULTI_PROCESS="$NAPCAT_DISABLE_MULTI_PROCESS" \
    NAPCAT_DISABLE_PIPE="$NAPCAT_DISABLE_PIPE" \
    NAPCAT_ENABLE_VERBOSE_LOG="$NAPCAT_ENABLE_VERBOSE_LOG" \
    LIBGL_ALWAYS_SOFTWARE="$LIBGL_ALWAYS_SOFTWARE" \
    LANG=C.UTF-8 \
    dbus-run-session -- "$compat" -- "$qq_binary" \
    --no-sandbox --disable-gpu --disable-dev-shm-usage --in-process-gpu \
    --disable-gpu-compositing --disable-features=Vulkan ${args[@]+"${args[@]}"}
