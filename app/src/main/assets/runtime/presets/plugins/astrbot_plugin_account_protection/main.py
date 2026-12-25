"""账号保护模式：全局限频、群聊主动限额、私聊陌生人冷却、内容过滤、夜间静默、异常暂停与新号模式。

默认保守档。所有配置/状态读写都在 asyncio.to_thread 中完成，不阻塞 AstrBot 事件循环；
任何异常只记日志并放行原始结果，绝不影响消息处理或 AstrBot 启动。
"""
import asyncio
import json
import os
import random
import re
import time
from pathlib import Path

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

SETTINGS_PATH = Path("/persistent/manager/account-protection.json")
STATE_PATH = Path("/persistent/manager/account-protection-state.json")
GUARD_PATH = Path("/persistent/manager/account-guard.json")
GROUP_ACTIVITY_PATH = Path("/persistent/astrbot/data/group_participation_state_activity.json")
CONFIG_PATH = Path("/persistent/astrbot/data/cmd_config.json")

CONSERVATIVE_LIMITS = {
    "send_delay_min_seconds": 2,
    "send_delay_max_seconds": 6,
    "session_min_interval_seconds": 9,
    "minute_limit": 6,
    "hour_limit": 40,
    "day_limit": 200,
    "group_hour_limit": 8,
    "group_day_limit": 30,
    "private_recent_days": 7,
    "stranger_cooldown_seconds": 120,
    "max_reply_chars": 500,
    "quiet_start_hour": 23,
    "quiet_end_hour": 7,
    "new_account_mode": True,
    "block_links": True,
    "block_qr": True,
    "block_phone": True,
    "block_duplicate": True,
    "block_media": True,
    "no_reply_window_seconds": 600,
    "proactive_stop_after": 2,
    "proactive_pause_seconds": 3600,
    "abnormal_cooldown_seconds": 1800,
}

STANDARD_LIMITS = {
    **CONSERVATIVE_LIMITS,
    "send_delay_min_seconds": 1,
    "send_delay_max_seconds": 3,
    "session_min_interval_seconds": 4,
    "minute_limit": 15,
    "hour_limit": 120,
    "day_limit": 600,
    "group_hour_limit": 30,
    "group_day_limit": 120,
    "private_recent_days": 30,
    "stranger_cooldown_seconds": 30,
    "max_reply_chars": 1200,
    "new_account_mode": False,
    "abnormal_cooldown_seconds": 600,
}

MEDIA_TYPES = frozenset({"image", "picture", "img", "video", "record", "file"})
URL_RE = re.compile(r"\[([^\]]+)\]\((https?://[^)]+)\)|https?://[^\s<>()\[\]{}，。！？、；：]+|www\.[^\s<>()\[\]{}，。！？、；：]+", re.I)
QR_RE = re.compile(r"(?:二维码|扫码|扫一扫|qrcode|qr\s*code)", re.I)
PHONE_RE = re.compile(r"(?<!\d)(?:\+?86[-\s]?)?1[3-9]\d{9}(?!\d)|(?<!\d)0\d{2,3}[-\s]?\d{7,8}(?!\d)")
DUP_STRIP_RE = re.compile(r"[\s。！？!?.,，、；;：:~～…]+")
VISIBLE_RE = re.compile(r"[\w\u4e00-\u9fff]", re.U)


def _as_int(value, default):
    try:
        if isinstance(value, bool):
            return default
        return int(value)
    except Exception:
        return default


def _as_bool(value, default):
    return bool(value) if isinstance(value, bool) else default


def normalize_limits(raw):
    if not isinstance(raw, dict):
        raw = {}
    defaults = CONSERVATIVE_LIMITS
    result = {}
    for key, default in defaults.items():
        if isinstance(default, bool):
            result[key] = _as_bool(raw.get(key), default)
        else:
            result[key] = _as_int(raw.get(key), default)
    result["send_delay_min_seconds"] = max(0, min(60, result["send_delay_min_seconds"]))
    result["send_delay_max_seconds"] = max(result["send_delay_min_seconds"], min(120, result["send_delay_max_seconds"]))
    result["session_min_interval_seconds"] = max(0, min(600, result["session_min_interval_seconds"]))
    result["minute_limit"] = max(0, min(10000, result["minute_limit"]))
    result["hour_limit"] = max(0, min(100000, result["hour_limit"]))
    result["day_limit"] = max(0, min(1000000, result["day_limit"]))
    result["group_hour_limit"] = max(0, min(10000, result["group_hour_limit"]))
    result["group_day_limit"] = max(0, min(100000, result["group_day_limit"]))
    result["private_recent_days"] = max(1, min(365, result["private_recent_days"]))
    result["stranger_cooldown_seconds"] = max(0, min(3600, result["stranger_cooldown_seconds"]))
    result["max_reply_chars"] = max(20, min(5000, result["max_reply_chars"]))
    result["quiet_start_hour"] = max(0, min(23, result["quiet_start_hour"]))
    result["quiet_end_hour"] = max(0, min(23, result["quiet_end_hour"]))
    result["no_reply_window_seconds"] = max(30, min(3600, result["no_reply_window_seconds"]))
    result["proactive_stop_after"] = max(1, min(10, result["proactive_stop_after"]))
    result["proactive_pause_seconds"] = max(60, min(86400, result["proactive_pause_seconds"]))
    result["abnormal_cooldown_seconds"] = max(60, min(86400, result["abnormal_cooldown_seconds"]))
    return result


def new_account_factor(first_used_at, now, enabled):
    if not enabled or not first_used_at or first_used_at <= 0:
        return 1.0
    age = max(0.0, now - float(first_used_at))
    if age < 3 * 86400:
        return 0.5
    if age < 7 * 86400:
        return 0.75
    return 1.0


def new_account_day(first_used_at, now):
    if not first_used_at or first_used_at <= 0:
        return 1
    return int(max(0.0, now - float(first_used_at)) // 86400) + 1


def effective_limit(limit, factor):
    if limit <= 0:
        return 0
    return max(1, int(limit * factor))


def is_quiet_hour(hour, start_hour, end_hour):
    if start_hour == end_hour:
        return False
    if start_hour < end_hour:
        return start_hour <= hour < end_hour
    return hour >= start_hour or hour < end_hour


def filter_text(text, limits):
    if not isinstance(text, str):
        return ""
    value = text
    if limits.get("block_links", True):
        value = URL_RE.sub(lambda match: match.group(1) or "", value)
    if limits.get("block_qr", True):
        value = QR_RE.sub("", value)
    if limits.get("block_phone", True):
        value = PHONE_RE.sub("", value)
    value = re.sub(r"[ \t]{2,}", " ", value)
    value = re.sub(r"\n{3,}", "\n\n", value).strip()
    if not VISIBLE_RE.search(value):
        return ""
    limit = limits.get("max_reply_chars", 500)
    if limit > 0 and len(value) > limit:
        value = value[:limit].rstrip()
    return value


def normalize_duplicate(text):
    return DUP_STRIP_RE.sub("", str(text or "").lower())


def _day_key(now):
    return time.strftime("%Y-%m-%d", time.localtime(now))


def _minute_key(now):
    return int(now // 60)


def _hour_key(now):
    return int(now // 3600)


def _atomic_write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    os.replace(temporary, path)


def _read_json(path):
    try:
        if not path.is_file() or path.stat().st_size > 2 * 1024 * 1024:
            return {}
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, dict) else {}
    except Exception:
        return {}


def _normalize_state(raw, now):
    state = dict(raw) if isinstance(raw, dict) else {}
    state["schema"] = 1
    first = _as_int(state.get("first_used_at"), 0)
    if first <= 0:
        first = int(now)
    state["first_used_at"] = first
    day_key = _day_key(now)
    if state.get("day_key") != day_key:
        state["day_key"] = day_key
        state["sent_today"] = 0
    else:
        state["sent_today"] = max(0, _as_int(state.get("sent_today"), 0))
    minute_key = _minute_key(now)
    if state.get("minute_key") != minute_key:
        state["minute_key"] = minute_key
        state["sent_minute"] = 0
    else:
        state["sent_minute"] = max(0, _as_int(state.get("sent_minute"), 0))
    hour_key = _hour_key(now)
    if state.get("hour_key") != hour_key:
        state["hour_key"] = hour_key
        state["sent_hour"] = 0
    else:
        state["sent_hour"] = max(0, _as_int(state.get("sent_hour"), 0))
    for key in ("last_sent_by_session", "groups", "private", "recent_replies"):
        if not isinstance(state.get(key), dict):
            state[key] = {}
    return state


def _normalize_group_state(raw, now):
    group = dict(raw) if isinstance(raw, dict) else {}
    hour_key = _hour_key(now)
    if group.get("hour_key") != hour_key:
        group["hour_key"] = hour_key
        group["sent_hour"] = 0
    else:
        group["sent_hour"] = max(0, _as_int(group.get("sent_hour"), 0))
    day_key = _day_key(now)
    if group.get("day_key") != day_key:
        group["day_key"] = day_key
        group["sent_day"] = 0
    else:
        group["sent_day"] = max(0, _as_int(group.get("sent_day"), 0))
    group["no_reply_streak"] = max(0, _as_int(group.get("no_reply_streak"), 0))
    group["last_proactive_at"] = float(group.get("last_proactive_at") or 0)
    group["proactive_paused_until"] = float(group.get("proactive_paused_until") or 0)
    return group


def _component_kind(component):
    try:
        if isinstance(component, dict):
            kind = str(component.get("type", "")).strip().lower()
            if kind in ("plain", "text", "str"):
                return "plain"
            if kind in MEDIA_TYPES:
                return "media"
            return "other"
        name = type(component).__name__.lower()
        ctype = getattr(component, "type", None)
        value = getattr(ctype, "name", None) or getattr(ctype, "value", None) or str(ctype or "")
        value = str(value).strip().lower()
        if name in ("plain", "text") or value in ("plain", "text", "str"):
            return "plain"
        if name in MEDIA_TYPES or name in ("imagecomponent", "videocomponent") or value in MEDIA_TYPES:
            return "media"
        return "other"
    except Exception:
        return "other"


def _component_text(component):
    try:
        if isinstance(component, dict):
            data = component.get("data")
            if isinstance(data, dict):
                return str(data.get("text", "") or "")
            return str(component.get("text", "") or "")
        return str(getattr(component, "text", "") or "")
    except Exception:
        return ""


def _set_component_text(component, value):
    try:
        if isinstance(component, dict):
            data = component.get("data")
            if isinstance(data, dict):
                data["text"] = value
            else:
                component["text"] = value
            return
        component.text = value
    except Exception:
        pass


def _get_event_extra(event, key, default=None):
    try:
        getter = getattr(event, "get_extra", None)
        if callable(getter):
            try:
                value = getter(key, default)
            except TypeError:
                value = getter(key)
            if value is not None:
                return value
    except Exception:
        pass
    extras = getattr(event, "extras", None)
    if isinstance(extras, dict) and key in extras:
        return extras.get(key)
    return getattr(event, key, default)


class AccountProtection(Star):
    def __init__(self, context: Context):
        super().__init__(context)
        self._lock = asyncio.Lock()
        self._block_log_at = {}

    async def initialize(self):
        try:
            await asyncio.to_thread(self._ensure_state_initialized)
        except Exception as exc:
            logger.warning(f"[account_protection] init skipped: {type(exc).__name__}")

    def _now(self):
        return time.time()

    def _sleep(self, seconds):
        return asyncio.sleep(seconds)

    def _load_settings(self):
        raw = _read_json(SETTINGS_PATH)
        mode = str(raw.get("mode") or "conservative").strip().lower()
        if mode not in ("standard", "conservative", "custom"):
            mode = "conservative"
        if mode == "standard":
            limits = dict(STANDARD_LIMITS)
        elif mode == "conservative":
            limits = dict(CONSERVATIVE_LIMITS)
        else:
            limits = normalize_limits(raw.get("limits"))
        return {"mode": mode, "limits": limits}

    def _load_state(self, now):
        return _normalize_state(_read_json(STATE_PATH), now)

    def _load_guard(self):
        raw = _read_json(GUARD_PATH)
        status = str(raw.get("status") or "ok").strip().lower()
        return {
            "status": status,
            "reason": str(raw.get("reason") or ""),
            "cooldown_until_ms": _as_int(raw.get("cooldown_until_ms"), 0),
        }

    @staticmethod
    def _guard_blocked(guard, now):
        if guard.get("status") != "abnormal":
            return False
        until = float(guard.get("cooldown_until_ms") or 0) / 1000.0
        return until <= 0 or now < until

    def _write_state(self, state):
        _atomic_write_json(STATE_PATH, state)

    def _group_activity_times(self, umo):
        raw = _read_json(GROUP_ACTIVITY_PATH)
        values = raw.get(umo)
        if not isinstance(values, list):
            return []
        return [float(item) for item in values if isinstance(item, (int, float))]

    def _ensure_state_initialized(self):
        now = self._now()
        settings = self._load_settings()
        limits = settings["limits"]
        raw_state = _read_json(STATE_PATH)
        state = _normalize_state(raw_state, now)
        if not raw_state or _as_int(raw_state.get("first_used_at"), 0) <= 0:
            # Existing installations already have an older AstrBot config: do not treat them
            # as brand-new accounts for the first three days after upgrading.
            try:
                config_mtime = CONFIG_PATH.stat().st_mtime
                if 0 < config_mtime < now:
                    state["first_used_at"] = int(min(now, config_mtime))
            except Exception:
                pass
        factor = new_account_factor(state.get("first_used_at"), now, limits.get("new_account_mode", True))
        state["new_account_factor"] = factor
        state["new_account_day"] = new_account_day(state.get("first_used_at"), now)
        state["today_limit"] = effective_limit(limits.get("day_limit", 0), factor)
        state["minute_limit"] = effective_limit(limits.get("minute_limit", 0), factor)
        state["hour_limit"] = effective_limit(limits.get("hour_limit", 0), factor)
        state["updated_at"] = int(now)
        self._write_state(state)

    def _event_meta(self, event):
        umo = str(getattr(event, "unified_msg_origin", "") or "")
        try:
            is_private = bool(event.is_private_chat())
        except Exception:
            is_private = "FriendMessage" in umo or ":Friend:" in umo
        decision = _get_event_extra(event, "group_participation_decision")
        plan = _get_event_extra(event, "group_participation_reply_plan")
        proactive = (not is_private) and (isinstance(decision, dict) or isinstance(plan, dict))
        return {
            "umo": umo,
            "is_private": is_private,
            "is_group": not is_private,
            "is_group_proactive": proactive,
        }

    def _prepare_send(self, meta, components, now):
        settings = self._load_settings()
        limits = settings["limits"]
        state = self._load_state(now)
        guard = self._load_guard()
        factor = new_account_factor(state.get("first_used_at"), now, limits.get("new_account_mode", True))
        state["new_account_factor"] = factor
        state["new_account_day"] = new_account_day(state.get("first_used_at"), now)
        state["today_limit"] = effective_limit(limits.get("day_limit", 0), factor)
        state["minute_limit"] = effective_limit(limits.get("minute_limit", 0), factor)
        state["hour_limit"] = effective_limit(limits.get("hour_limit", 0), factor)
        state["updated_at"] = int(now)

        def blocked(reason, persist=False):
            return {"allowed": False, "reason": reason, "state": state if persist else None, "persist": persist}

        if self._guard_blocked(guard, now):
            return blocked("account_guard")

        # Content filter and media removal.
        keep_indices = []
        clean_texts = {}
        remaining = limits.get("max_reply_chars", 500)
        for index, component in enumerate(components):
            kind = component["kind"]
            if kind == "media":
                if limits.get("block_media", True):
                    continue
                keep_indices.append(index)
                continue
            if kind == "other":
                keep_indices.append(index)
                continue
            if remaining <= 0:
                continue
            text = filter_text(component.get("text", ""), {**limits, "max_reply_chars": remaining})
            if text:
                clean_texts[index] = text
                remaining = max(0, remaining - len(text))
                keep_indices.append(index)
        candidate_text = " ".join(clean_texts.values()).strip()
        if not candidate_text:
            return blocked("empty_after_filter")

        if meta.get("is_group_proactive"):
            hour = time.localtime(now).tm_hour
            if is_quiet_hour(hour, limits.get("quiet_start_hour", 23), limits.get("quiet_end_hour", 7)):
                return blocked("quiet_hours")

        # Private friend / stranger cooldown.
        if meta.get("is_private"):
            umo = meta["umo"]
            raw_entry = state["private"].get(umo)
            entry = dict(raw_entry) if isinstance(raw_entry, dict) else {}
            last = float(entry.get("last_interaction_at") or 0)
            recent_window = limits.get("private_recent_days", 7) * 86400
            if last <= 0 or now - last > recent_window:
                first_seen = float(entry.get("first_seen_at") or 0)
                if first_seen <= 0 or last > 0:
                    first_seen = now
                    entry["first_seen_at"] = now
                    entry["last_interaction_at"] = 0
                    state["private"][umo] = entry
                    return blocked("stranger_cooldown", persist=True)
                if now - first_seen < limits.get("stranger_cooldown_seconds", 120):
                    state["private"][umo] = entry
                    return blocked("stranger_cooldown", persist=True)
            else:
                entry["first_seen_at"] = float(entry.get("first_seen_at") or last)
                state["private"][umo] = entry

        # Group proactive limits and consecutive-no-reply pause.
        group_entry = None
        proactive_streak = 0
        if meta.get("is_group_proactive"):
            umo = meta["umo"]
            group_entry = _normalize_group_state(state["groups"].get(umo), now)
            if now < group_entry["proactive_paused_until"]:
                state["groups"][umo] = group_entry
                return blocked("group_proactive_paused", persist=True)
            if group_entry["proactive_paused_until"] > 0:
                group_entry["proactive_paused_until"] = 0
                group_entry["no_reply_streak"] = 0
                group_entry["last_proactive_at"] = 0
            hour_limit = effective_limit(limits.get("group_hour_limit", 0), factor)
            day_limit = effective_limit(limits.get("group_day_limit", 0), factor)
            if hour_limit > 0 and group_entry["sent_hour"] >= hour_limit:
                return blocked("group_hour_limit")
            if day_limit > 0 and group_entry["sent_day"] >= day_limit:
                return blocked("group_day_limit")
            last_proactive = group_entry["last_proactive_at"]
            if last_proactive > 0:
                window = limits.get("no_reply_window_seconds", 600)
                end = min(now, last_proactive + window)
                activity = self._group_activity_times(umo)
                followup = any(last_proactive + 1.0 < stamp <= end for stamp in activity)
                proactive_streak = 0 if followup else group_entry["no_reply_streak"] + 1
                if proactive_streak >= limits.get("proactive_stop_after", 2):
                    group_entry["no_reply_streak"] = proactive_streak
                    group_entry["proactive_paused_until"] = now + limits.get("proactive_pause_seconds", 3600)
                    state["groups"][umo] = group_entry
                    return blocked("group_no_reply_stop", persist=True)
            else:
                proactive_streak = 0
            group_entry["no_reply_streak"] = proactive_streak

        # Global caps.
        minute_limit = effective_limit(limits.get("minute_limit", 0), factor)
        hour_limit = effective_limit(limits.get("hour_limit", 0), factor)
        day_limit = effective_limit(limits.get("day_limit", 0), factor)
        if minute_limit > 0 and state["sent_minute"] >= minute_limit:
            return blocked("minute_limit")
        if hour_limit > 0 and state["sent_hour"] >= hour_limit:
            return blocked("hour_limit")
        if day_limit > 0 and state["sent_today"] >= day_limit:
            return blocked("day_limit")

        if limits.get("block_duplicate", True):
            normalized = normalize_duplicate(candidate_text)
            recent = state["recent_replies"].get(meta["umo"], [])
            if normalized and isinstance(recent, list) and normalized in recent:
                return blocked("duplicate_reply")

        # Reserve counts and calculate delay.
        delay_min = limits.get("send_delay_min_seconds", 2)
        delay_max = limits.get("send_delay_max_seconds", 6)
        base_delay = random.uniform(delay_min, delay_max) if delay_max > 0 else 0.0
        last_session = float(state["last_sent_by_session"].get(meta["umo"]) or 0)
        min_wait = max(0.0, limits.get("session_min_interval_seconds", 9) - (now - last_session))
        delay = max(0.0, base_delay, min_wait)
        send_at = now + delay
        state["sent_minute"] += 1
        state["sent_hour"] += 1
        state["sent_today"] += 1
        state["last_sent_by_session"][meta["umo"]] = send_at
        state["updated_at"] = int(send_at)
        if limits.get("block_duplicate", True):
            normalized = normalize_duplicate(candidate_text)
            if normalized:
                recent = state["recent_replies"].get(meta["umo"], [])
                recent = list(recent) if isinstance(recent, list) else []
                recent.append(normalized)
                state["recent_replies"][meta["umo"]] = recent[-10:]
        if meta.get("is_private"):
            umo = meta["umo"]
            raw_entry = state["private"].get(umo)
            entry = dict(raw_entry) if isinstance(raw_entry, dict) else {}
            entry["first_seen_at"] = float(entry.get("first_seen_at") or now)
            entry["last_interaction_at"] = send_at
            state["private"][umo] = entry
        if meta.get("is_group_proactive") and group_entry is not None:
            umo = meta["umo"]
            group_entry["sent_hour"] += 1
            group_entry["sent_day"] += 1
            group_entry["last_proactive_at"] = send_at
            state["groups"][umo] = group_entry
        elif meta.get("is_group"):
            umo = meta["umo"]
            existing = state["groups"].get(umo)
            if isinstance(existing, dict) and (existing.get("proactive_paused_until") or existing.get("no_reply_streak")):
                reset = _normalize_group_state(existing, now)
                reset["no_reply_streak"] = 0
                reset["proactive_paused_until"] = 0
                state["groups"][umo] = reset

        return {
            "allowed": True,
            "reason": "",
            "delay": delay,
            "state": state,
            "keep_indices": set(keep_indices),
            "clean_texts": clean_texts,
        }

    def _log_block(self, reason):
        now = time.monotonic()
        last = self._block_log_at.get(reason, 0.0)
        if now - last < 30.0:
            return
        self._block_log_at[reason] = now
        logger.info(f"[account_protection] blocked: {reason}")

    @staticmethod
    def _suppress(event, result):
        try:
            event.stop_event()
        except Exception:
            pass
        try:
            event.clear_result()
        except Exception:
            pass
        try:
            chain = getattr(result, "chain", None)
            if isinstance(chain, list):
                chain.clear()
        except Exception:
            pass

    @staticmethod
    def _apply_chain(result, keep_indices, clean_texts):
        chain = getattr(result, "chain", None)
        if not isinstance(chain, list):
            return
        new_chain = []
        for index, component in enumerate(list(chain)):
            if index not in keep_indices:
                continue
            if index in clean_texts:
                _set_component_text(component, clean_texts[index])
            new_chain.append(component)
        try:
            result.chain = new_chain
        except Exception:
            chain[:] = new_chain

    @filter.on_decorating_result()
    async def protect_send(self, event):
        try:
            result = event.get_result()
            if result is None or not getattr(result, "chain", None):
                return
            checker = getattr(result, "is_llm_result", None)
            content_type = getattr(getattr(result, "result_content_type", None), "name", "")
            is_stream_finish = str(content_type).upper() == "STREAMING_FINISH"
            if callable(checker) and not checker() and not is_stream_finish:
                return
            meta = self._event_meta(event)
            components = [
                {"kind": _component_kind(component), "text": _component_text(component)}
                for component in list(result.chain)
            ]
            async with self._lock:
                now = self._now()
                prepared = await asyncio.to_thread(self._prepare_send, meta, components, now)
                if not prepared.get("allowed"):
                    if prepared.get("persist") and prepared.get("state") is not None:
                        await asyncio.to_thread(self._write_state, prepared["state"])
                    self._log_block(prepared.get("reason", "blocked"))
                    self._suppress(event, result)
                    return
                delay = float(prepared.get("delay") or 0)
                if delay > 0:
                    await self._sleep(delay)
                guard = await asyncio.to_thread(self._load_guard)
                if self._guard_blocked(guard, self._now()):
                    self._log_block("account_guard")
                    self._suppress(event, result)
                    return
                await asyncio.to_thread(self._write_state, prepared["state"])
                self._apply_chain(result, prepared["keep_indices"], prepared["clean_texts"])
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            # Fail-open: any protection error must never block normal message handling.
            logger.warning(f"[account_protection] skipped: {type(exc).__name__}")
