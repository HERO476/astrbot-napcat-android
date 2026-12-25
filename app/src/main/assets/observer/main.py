"""Read-only, expiring local adapter observations; never sends messages or actions.

All filesystem I/O, hashing and package metadata scans run in a worker thread via
asyncio.to_thread so a slow device or PRoot filesystem can never block AstrBot's event loop.
"""
import asyncio
import contextlib
import hashlib
import importlib.metadata
import json
import os
import time
from pathlib import Path

from astrbot.api import logger
from astrbot.api.star import Star

CONFIG_PATH = Path("/persistent/astrbot/data/cmd_config.json")
ONEBOT_TARGET = Path("/persistent/manager/onebot-observation.json")
PLATFORM_TARGET = Path("/persistent/manager/platform-observation.json")
OBSERVE_INTERVAL_SECONDS = 2.0
FULL_SCAN_INTERVAL_SECONDS = 10.0
ERROR_LOG_INTERVAL_SECONDS = 60.0


def digest(nonce, value):
    return hashlib.sha256((nonce + ":" + value).encode()).hexdigest()


def fingerprint(nonce, config):
    return digest(nonce, "\0".join(str(value) for value in (
        config["id"], config["ws_reverse_host"], int(config["ws_reverse_port"]),
        config.get("ws_reverse_token") or "",
    )))


def _boottime_ms():
    try:
        return int(time.clock_gettime(time.CLOCK_BOOTTIME) * 1000)
    except Exception:
        return int(time.monotonic() * 1000)


def _query_aiocqhttp_supported():
    try:
        return importlib.metadata.version("aiocqhttp") == "1.4.4"
    except importlib.metadata.PackageNotFoundError:
        return False
    except Exception:
        return False


def _read_config_bytes():
    return CONFIG_PATH.read_bytes()


def _atomic_write_json(target, value):
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(".tmp")
    temporary.write_text(json.dumps(value, separators=(",", ":")), encoding="utf-8")
    os.replace(temporary, target)


class AndroidConnectionObserver(Star):
    async def initialize(self):
        self.nonce = os.environ.get("ASTRBOT_MANAGER_OBSERVATION_NONCE", "")
        self._supported = False
        self._supported_checked = False
        self._config_cache = None
        self._last_full_scan = 0.0
        self._last_error_log = 0.0
        self.task = asyncio.create_task(self.observe()) if self.nonce else None

    async def terminate(self):
        if self.task:
            self.task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self.task

    def _log_error(self, exc):
        now = time.monotonic()
        if now - self._last_error_log < ERROR_LOG_INTERVAL_SECONDS:
            return
        self._last_error_log = now
        # Never log upstream configuration, accounts, credentials or message contents.
        logger.warning(f"[android_observer] observation skipped: {type(exc).__name__}")

    async def _supported_once(self):
        if not self._supported_checked:
            self._supported = await asyncio.to_thread(_query_aiocqhttp_supported)
            self._supported_checked = True
        return self._supported

    async def observe(self):
        while True:
            try:
                await self.observe_once()
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                self._log_error(exc)
            await asyncio.sleep(OBSERVE_INTERVAL_SECONDS)

    async def observe_once(self):
        supported = await self._supported_once()
        aiocqhttp_platforms, message_platforms = self._snapshot_platforms()
        now_monotonic = time.monotonic()
        await asyncio.to_thread(
            self._collect_and_write,
            supported,
            aiocqhttp_platforms,
            message_platforms,
            now_monotonic,
        )

    def _snapshot_platforms(self):
        aiocqhttp_platforms = []
        message_platforms = []
        try:
            platforms = list(self.context.platform_manager.get_insts())
        except Exception:
            platforms = []
        for platform in platforms:
            try:
                config = dict(getattr(platform, "config", {}) or {})
            except Exception:
                continue
            kind = config.get("type")
            if kind == "aiocqhttp" and config.get("enable") is True:
                bot = getattr(platform, "bot", None)
                api = getattr(bot, "_wsr_api_clients", None)
                events = getattr(bot, "_wsr_event_clients", None)
                shape = isinstance(api, dict) and isinstance(events, set)
                universal_accounts = []
                partial = False
                if shape:
                    universal = {ws for ws in api.values() if ws in events}
                    universal_accounts = [
                        str(account) for account, ws in api.items() if ws in universal
                    ]
                    partial = (
                        any(ws not in universal for ws in api.values())
                        or any(ws not in universal for ws in events)
                    )
                aiocqhttp_platforms.append({
                    "config": config,
                    "shape": shape,
                    "universal_accounts": universal_accounts,
                    "partial": partial,
                })
            elif kind in ("qq_official", "qq_official_webhook", "weixin_oc"):
                state = getattr(getattr(platform, "status", None), "value", "unknown")
                if state not in ("pending", "running", "error", "stopped"):
                    state = "unknown"
                message_platforms.append({
                    "kind": kind,
                    "id": str(config.get("id", "")),
                    "config": config,
                    "status": state,
                })
        return aiocqhttp_platforms, message_platforms

    def _collect_and_write(self, supported, aiocqhttp_platforms, message_platforms, now_monotonic):
        first_error = None
        try:
            self._write_platform_observation(message_platforms, now_monotonic)
        except Exception as exc:
            first_error = exc
        try:
            self._write_onebot_observation(supported, aiocqhttp_platforms)
        except Exception as exc:
            if first_error is None:
                first_error = exc
        if first_error is not None:
            raise first_error

    def _read_config_cached(self, now_monotonic):
        mtime_ns = -1
        size = -1
        try:
            stat = CONFIG_PATH.stat()
            mtime_ns = stat.st_mtime_ns
            size = stat.st_size
        except OSError:
            pass
        cache = self._config_cache
        if (
            cache is None
            or now_monotonic - self._last_full_scan >= FULL_SCAN_INTERVAL_SECONDS
            or cache[0] != mtime_ns
            or cache[1] != size
        ):
            config = _read_config_bytes()
            configured = json.loads(config).get("platform", []) or []
            config_digest = hashlib.sha256((self.nonce + ":").encode() + config).hexdigest()
            cache = (mtime_ns, size, config_digest, configured)
            self._config_cache = cache
            self._last_full_scan = now_monotonic
        return cache

    def _write_platform_observation(self, message_platforms, now_monotonic):
        # Only documented adapter lifecycle states, never accounts, credentials,
        # QR codes, error text or message contents. RUNNING is not proof that a
        # remote Webhook callback or message round trip has succeeded.
        _mtime, _size, config_digest, configured = self._read_config_cached(now_monotonic)
        entries = []
        for item in message_platforms:
            kind = item["kind"]
            # An edited disk configuration can precede adapter replacement. Never
            # label that new configuration with an old instance's lifecycle.
            matches = [
                entry for entry in configured
                if isinstance(entry, dict) and entry.get("type") == kind
                and entry.get("id") == item["id"]
            ]
            if len(matches) != 1 or matches[0] != item["config"]:
                continue
            entries.append({
                "key": digest(self.nonce, kind + "\0" + item["id"]),
                "status": item["status"],
            })
        value = {
            "schema": 1,
            "nonce": self.nonce,
            "elapsedMs": _boottime_ms(),
            "configDigest": config_digest,
            "adapters": entries,
        }
        _atomic_write_json(PLATFORM_TARGET, value)

    def _write_onebot_observation(self, supported, aiocqhttp_platforms):
        adapters = []
        for item in aiocqhttp_platforms:
            config = item["config"]
            entry = {
                "fingerprint": fingerprint(self.nonce, config),
                "supported": False,
                "universal": [],
                "partial": False,
            }
            if supported and item["shape"]:
                entry.update(
                    supported=True,
                    universal=[
                        digest(self.nonce, account)
                        for account in item["universal_accounts"]
                    ],
                    partial=bool(item["partial"]),
                )
            adapters.append(entry)
        value = {
            "schema": 1,
            "nonce": self.nonce,
            "elapsedMs": _boottime_ms(),
            "adapters": adapters,
        }
        _atomic_write_json(ONEBOT_TARGET, value)
