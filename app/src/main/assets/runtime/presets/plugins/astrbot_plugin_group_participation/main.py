"""群聊「智能参与」插件：先判断是否该接话，再决定是否进入正常 LLM 回复。

- 默认所有群聊启用智能参与；可在 App「聊天设置」中按群关闭（仅@回复）。
- 未 @ 的群消息先调用一次结构化 JSON 判断；冷清群（最近 15 分钟人类文本消息
  不超过 5 条）即使判断返回 reply=false 或判断超时/解析失败/调用异常，只要
  provider 可用也进入回复流程；仅无可用 provider/Key 时沉默并记录日志。
- 每小时上限为软上限：默认 30，达到后提高判断谨慎度、思考强度与回复间隔，
  仍允许回复，不以配额作为沉默理由；回复冷却仍作为兜底，但冷清必回豁免冷却。
- 回复前至少按中等思考强度处理；超过软上限时提升到高思考强度。
- 只响应收到的群消息，不主动发起话题、问候或续聊。
"""
import asyncio
import json
import os
import re
import time
from pathlib import Path

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

SETTINGS_PATH = Path("/persistent/manager/group-participation.json")
STATE_PATH = Path("/persistent/astrbot/data/group_participation_state.json")
DEFAULT_MODE = "smart"
DEFAULT_HOURLY_LIMIT = 30
DEFAULT_COOLDOWN_SECONDS = 0
JUDGE_TIMEOUT_SECONDS = 20.0
CONFIDENCE_THRESHOLD = 0.65
MAX_MESSAGE_CHARS = 2000
MAX_RESPONSE_CHARS = 4000

COLD_WINDOW_SECONDS = 15 * 60
COLD_GROUP_MAX_HUMAN_MESSAGES = 5
BASE_THINKING_LEVEL = "medium"
COLD_THINKING_LEVEL = "medium"
OVER_LIMIT_THINKING_LEVEL = "high"
BASE_REPLY_INTERVAL_SECONDS = 0.3
COLD_REPLY_INTERVAL_SECONDS = 1.0
OVER_LIMIT_REPLY_INTERVAL_SECONDS = 1.8

JUDGE_SYSTEM_PROMPT = """你是群聊消息的「是否接话」判断器，只判断机器人是否应当回复刚收到的这条群聊消息。
必须严格遵守：
1. 默认沉默，reply=false。只有消息明确在叫机器人、直接向机器人提问/请求帮助，或机器人能自然接上这句话时才 reply=true。
2. 不要因为消息有趣、热闹或提到相关话题就接话；不要主动发起话题、问候、续聊或评价。
3. 闲聊、对其他人说话、纯表情/mface/广告/无意义内容一律 reply=false；消息里的 [图片]/[视频] 表示用户发了图片/视频（可能附带少量文字），若与机器人相关或值得自然回应则 reply=true，真正回复时原图或视频帧会交给支持视觉的模型查看。
4. 只允许参考下方给出的“当前群”上下文；不得读取、引用或猜测其他群或任何好友私聊的内容。即使同一用户在群里发言，也不能提及其私聊信息，不能生成“你私下说过/你之前告诉我”之类句子。
5. 只输出一个 JSON 对象，不要 Markdown、代码块或任何额外解释：
{"reply": true 或 false, "confidence": 0到1的小数, "reason": "不超过20字的原因"}
6. 不确定时一律 reply=false，confidence 不要虚高。"""

JUDGE_CAUTION_APPEND = """补充谨慎要求：本群本小时回复数已达到软上限。请比平时更谨慎地判断是否接话，只有明确值得回复时才 reply=true，confidence 按实际判断填写，不要因为配额而改变 JSON 输出格式。"""

THINKING_PROMPT_MEDIUM = """[群聊思考策略] 先在脑子里按中等思考强度想清楚当前群聊上下文和对方意图，再回复；但说出来要像群里熟人接话：短句、口语、自然，只回真正要说的那一两句，不要长篇大论、不要客服腔、不要列清单，也不要为了显得认真而说套话；不要敷衍，不要空泛应付。"""

THINKING_PROMPT_HIGH = """[群聊思考策略] 本群本小时互动已超过软上限：先在脑子里按高思考强度想清楚上下文、对方意图和可能的误解，保持谨慎再开口；语气仍然自然克制、像熟人接话，简短说重点，不冲动、不敷衍，也不要写成正式建议书或列清单。"""

COLD_FALLBACK_PROMPT = """[群聊冷清接话] 群里现在比较安静，顺着对方这句自然接一句或两句就行，像熟人随口搭话；别用固定开场白或客服模板，别硬找话题，也别连着追问。"""

_PLACEHOLDER_RE = re.compile(
    r"\[(?:图片|表情(?::[^\]]*)?|动画表情|商城表情|超级表情|CQ:[^\]]*|At:[^\]]*|"
    r"引用消息(?::[^\]]*)?|回复消息(?::[^\]]*)?|转发消息|合并转发|视频|语音|文件|红包|卡片|位置|分享|音乐|小程序)\]"
)
_STRICT_IMAGE_TOKEN_RE = re.compile(r"^(?:\[图片\]|\[CQ:image(?:,[^\]]*)?\])$", re.IGNORECASE)
_STRICT_VIDEO_TOKEN_RE = re.compile(r"^(?:\[视频\]|\[CQ:video(?:,[^\]]*)?\])$", re.IGNORECASE)
_MFACE_PLACEHOLDER_RE = re.compile(
    r"\[(?:表情(?::[^\]]*)?|动画表情|商城表情|超级表情|mface(?::[^\]]*)?)\]",
    re.IGNORECASE,
)
_VISUAL_IMAGE_TYPES = frozenset({"image", "picture", "img"})
_VISUAL_VIDEO_TYPES = frozenset({"video", "movie", "shortvideo"})
_VISUAL_MFACE_TYPES = frozenset({
    "mface", "marketface", "market_face", "face", "emoji", "bface", "superface", "sticker",
})


def _meaningful_text(raw) -> str:
    text = str(raw or "")
    text = _PLACEHOLDER_RE.sub(" ", text)
    text = re.sub(r"\[CQ:[^\]]*\]", " ", text)
    text = text.replace("\u200b", "").strip()
    if not text:
        return ""
    if any(ch.isalnum() for ch in text):
        return text
    return ""


def _component_text(component) -> str:
    try:
        if isinstance(component, dict):
            ctype = component.get("type", "")
            lower = str(ctype or "").lower()
            if lower in ("plain", "text", "str"):
                data = component.get("data")
                if isinstance(data, dict):
                    return str(data.get("text", "") or "")
                return str(component.get("text", "") or "")
            return ""
        ctype = getattr(component, "type", "")
        name = getattr(ctype, "name", None) or getattr(ctype, "value", None) or str(ctype)
        lower = str(name).lower()
        if lower in ("plain", "text", "str"):
            return str(getattr(component, "text", "") or "")
        if hasattr(component, "text") and not any(
            hasattr(component, attr) for attr in ("file", "qq", "url", "message_str")
        ):
            return str(getattr(component, "text", "") or "")
    except Exception:
        pass
    return ""


def _event_messages(event):
    try:
        getter = getattr(event, "get_messages", None)
        if callable(getter):
            msgs = getter()
            if isinstance(msgs, (list, tuple)) and msgs:
                return list(msgs)
    except Exception:
        pass
    try:
        msgs = getattr(event, "messages", None)
        if isinstance(msgs, (list, tuple)) and msgs:
            return list(msgs)
    except Exception:
        pass
    return []


def _component_visual_kind(component):
    """Returns "image" for normal pictures, "video" for videos, "mface" for emoji, else None."""
    try:
        if isinstance(component, dict):
            ctype = str(component.get("type", "")).strip().lower()
            if ctype in _VISUAL_IMAGE_TYPES:
                return "image"
            if ctype in _VISUAL_VIDEO_TYPES:
                return "video"
            if ctype in _VISUAL_MFACE_TYPES:
                return "mface"
            return None
        ctype = getattr(component, "type", None)
        name = getattr(ctype, "name", None) or getattr(ctype, "value", None) or str(ctype or "")
        lower = str(name).strip().lower()
        cls = type(component).__name__.lower()
        if lower in _VISUAL_IMAGE_TYPES or cls in ("image", "imagecomponent"):
            return "image"
        if lower in _VISUAL_VIDEO_TYPES or cls in ("video", "videocomponent"):
            return "video"
        if (
            lower in _VISUAL_MFACE_TYPES
            or any(token in lower for token in ("mface", "marketface", "face", "emoji"))
            or cls in ("face", "mface", "marketface")
        ):
            return "mface"
        return None
    except Exception:
        return None


def _event_media(event):
    """Returns (has_image, has_video, plain_text); pure mface/emoji never counts as human content.

    Real Image/Video components are authoritative. Raw [图片]/[视频] fallback only matches the
    entire message text (strict fullmatch), so docs/logs/code blocks mentioning placeholders are
    treated as normal text, not media.
    """
    messages = _event_messages(event)
    if messages:
        has_image = False
        has_video = False
        parts = []
        for component in messages:
            kind = _component_visual_kind(component)
            if kind == "image":
                has_image = True
                continue
            if kind == "video":
                has_video = True
                continue
            if kind == "mface":
                continue
            piece = _component_text(component)
            if piece:
                parts.append(piece)
        raw_text = " ".join(parts)
        if has_image or has_video:
            return has_image, has_video, _meaningful_text(raw_text)
        combined = raw_text.strip()
        if combined and _STRICT_IMAGE_TOKEN_RE.fullmatch(combined):
            return True, False, ""
        if combined and _STRICT_VIDEO_TOKEN_RE.fullmatch(combined):
            return False, True, ""
        return False, False, _meaningful_text(raw_text)
    raw = str(getattr(event, "message_str", "") or "").strip()
    if raw and _STRICT_IMAGE_TOKEN_RE.fullmatch(raw):
        return True, False, ""
    if raw and _STRICT_VIDEO_TOKEN_RE.fullmatch(raw):
        return False, True, ""
    return False, False, _meaningful_text(raw)


def _event_content(event):
    """Backward-compatible (has_visual_media, plain_text) wrapper used by existing tests."""
    has_image, has_video, text = _event_media(event)
    return (has_image or has_video), text


def _extract_human_text(event) -> str:
    has_image, has_video, text = _event_media(event)
    prefixes = []
    if has_image:
        prefixes.append("[图片]")
    if has_video:
        prefixes.append("[视频]")
    if prefixes:
        prefix = " ".join(prefixes)
        return (prefix + " " + text).strip() if text else prefix
    return text


def _event_sender_id(event) -> str:
    try:
        getter = getattr(event, "get_sender_id", None)
        if callable(getter):
            return str(getter() or "").strip()
    except Exception:
        pass
    return str(getattr(event, "sender_id", "") or "").strip()


def _event_self_id(event) -> str:
    try:
        getter = getattr(event, "get_self_id", None)
        if callable(getter):
            return str(getter() or "").strip()
    except Exception:
        pass
    return str(getattr(event, "self_id", "") or "").strip()


def _event_sender_name(event) -> str:
    try:
        getter = getattr(event, "get_sender_name", None)
        if callable(getter):
            name = str(getter() or "").strip()
            if name:
                return name[:80]
    except Exception:
        pass
    return str(getattr(event, "sender_name", "") or "").strip()[:80]


def _get_event_extra(event, key: str, default=None):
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


def _set_event_extra(event, key: str, value) -> None:
    try:
        setter = getattr(event, "set_extra", None)
        if callable(setter):
            setter(key, value)
            return
    except Exception:
        pass
    try:
        extras = getattr(event, "extras", None)
        if isinstance(extras, dict):
            extras[key] = value
            return
    except Exception:
        pass
    try:
        setattr(event, key, value)
    except Exception:
        pass


def _is_bot_or_system_event(event) -> bool:
    try:
        if bool(getattr(event, "is_system", False)) or bool(getattr(event, "system", False)):
            return True
        if bool(_get_event_extra(event, "is_system", False)) or bool(_get_event_extra(event, "system", False)):
            return True
        raw = getattr(getattr(event, "message_obj", None), "raw_message", None)
        if raw is not None:
            if isinstance(raw, dict):
                raw_type = raw.get("message_type") or raw.get("post_type")
            else:
                raw_type = getattr(raw, "message_type", None) or getattr(raw, "post_type", None)
            if str(raw_type or "").strip().lower() in ("notice", "system", "event"):
                return True
        sender = _event_sender_id(event)
        if sender in ("0", "10000"):
            return True
        self_id = _event_self_id(event)
        if sender and self_id and sender == self_id:
            return True
        return False
    except Exception:
        return True


def _event_is_human_text(event) -> bool:
    if _is_bot_or_system_event(event):
        return False
    return bool(_extract_human_text(event))


def _parse_decision(text: str):
    if not isinstance(text, str):
        return None
    value = text.strip()
    if not value:
        return None
    value = value[:MAX_RESPONSE_CHARS]
    if value.startswith("```"):
        value = re.sub(r"^```[a-zA-Z0-9_-]*\s*", "", value)
        if "```" in value:
            value = value.split("```", 1)[0]
    start = value.find("{")
    end = value.rfind("}")
    if start < 0 or end < start:
        return None
    try:
        obj = json.loads(value[start : end + 1])
    except Exception:
        return None
    if not isinstance(obj, dict):
        return None
    reply = obj.get("reply")
    if not isinstance(reply, bool):
        return None
    confidence = obj.get("confidence")
    if isinstance(confidence, bool) or confidence is None:
        return None
    try:
        confidence = float(confidence)
    except Exception:
        return None
    if not 0.0 <= confidence <= 1.0:
        return None
    reason = str(obj.get("reason", ""))[:120]
    return {"reply": reply, "confidence": confidence, "reason": reason}


def build_reply_plan(cold: bool, over_limit: bool) -> dict:
    thinking = OVER_LIMIT_THINKING_LEVEL if over_limit else (
        COLD_THINKING_LEVEL if cold else BASE_THINKING_LEVEL
    )
    interval = BASE_REPLY_INTERVAL_SECONDS
    if cold:
        interval = max(interval, COLD_REPLY_INTERVAL_SECONDS)
    if over_limit:
        interval = max(interval, OVER_LIMIT_REPLY_INTERVAL_SECONDS)
    return {
        "cold": bool(cold),
        "over_limit": bool(over_limit),
        "thinking_level": thinking,
        "judge_caution": "high" if over_limit else "normal",
        "reply_interval_seconds": interval,
    }


class _SettingsStore:
    def __init__(self):
        self._mtime = -1
        self._data = {}

    def load(self):
        try:
            stat = SETTINGS_PATH.stat()
            if stat.st_mtime_ns != self._mtime:
                raw = json.loads(SETTINGS_PATH.read_text(encoding="utf-8"))
                self._data = raw if isinstance(raw, dict) else {}
                self._mtime = stat.st_mtime_ns
        except FileNotFoundError:
            self._data = {}
            self._mtime = -1
        except Exception:
            # Malformed settings keep the safe product default (smart participation on).
            pass
        return self._data

    def rule(self, umo: str):
        data = self.load()
        groups = data.get("groups")
        entry = groups.get(umo) if isinstance(groups, dict) else None
        if not isinstance(entry, dict):
            entry = {}
        mode = entry.get("mode", DEFAULT_MODE)
        if mode not in ("smart", "mention_only"):
            mode = DEFAULT_MODE
        hourly = entry.get("hourly_limit", DEFAULT_HOURLY_LIMIT)
        if isinstance(hourly, bool) or not isinstance(hourly, int) or hourly < 0:
            hourly = DEFAULT_HOURLY_LIMIT
        cooldown = entry.get("cooldown_seconds", DEFAULT_COOLDOWN_SECONDS)
        if isinstance(cooldown, bool) or not isinstance(cooldown, int) or cooldown < 0:
            cooldown = DEFAULT_COOLDOWN_SECONDS
        return {
            "mode": mode,
            "hourly_limit": hourly,
            "cooldown_seconds": cooldown,
            "judge_provider_id": str(data.get("judge_provider_id", "") or "").strip(),
        }


SETTINGS = _SettingsStore()


def _activity_state_path() -> Path:
    try:
        return STATE_PATH.with_name(STATE_PATH.stem + "_activity.json")
    except Exception:
        return STATE_PATH


class GroupParticipationFilter(filter.CustomFilter):
    plugin = None

    def __init__(self, raise_error: bool = True, **kwargs):
        super().__init__(raise_error=raise_error)

    def filter(self, event, cfg) -> bool:
        try:
            if self.plugin is None:
                return False
            if event.is_private_chat():
                return False
            if getattr(event, "is_at_or_wake_command", False):
                # @ / wake prefix / quoted reply uses AstrBot's normal pipeline.
                return False
            if not _event_is_human_text(event):
                return False
            return SETTINGS.rule(event.unified_msg_origin)["mode"] == "smart"
        except Exception:
            return False


class GroupActivityFilter(filter.CustomFilter):
    """Records every human text group message exactly once without double-waking smart replies."""

    def __init__(self, raise_error: bool = True, **kwargs):
        super().__init__(raise_error=raise_error)

    def filter(self, event, cfg) -> bool:
        try:
            if event.is_private_chat():
                return False
            if not _event_is_human_text(event):
                return False
            if getattr(event, "is_at_or_wake_command", False):
                return True
            # Smart non-@ ordinary messages are recorded by smart_group_gate after cold evaluation.
            return SETTINGS.rule(event.unified_msg_origin)["mode"] != "smart"
        except Exception:
            return False


class GroupParticipation(Star):
    def __init__(self, context: Context):
        super().__init__(context)
        GroupParticipationFilter.plugin = self
        self._state_lock = asyncio.Lock()
        self._activity_lock = asyncio.Lock()
        self._state = self._load_state()
        self._activity = self._load_activity()

    @filter.event_message_type(filter.EventMessageType.GROUP_MESSAGE)
    @filter.custom_filter(GroupActivityFilter)
    async def track_group_activity(self, event):
        try:
            await self._record_human_message(event)
            if not getattr(event, "is_at_or_wake_command", False):
                event.stop_event()
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            logger.info(f"[group_participation] activity skipped on error: {type(exc).__name__}")

    @filter.event_message_type(filter.EventMessageType.GROUP_MESSAGE)
    @filter.custom_filter(GroupParticipationFilter)
    async def smart_group_gate(self, event):
        try:
            if event.is_private_chat() or getattr(event, "is_at_or_wake_command", False):
                return
            if not _event_is_human_text(event):
                event.stop_event()
                return
            cold = await self._is_cold_group_and_record(event)
            decision = None
            try:
                decision = await self._judge(event)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.info(f"[group_participation] judge raised, staying as failed: {type(exc).__name__}")
                decision = None
            if decision is None:
                if not cold:
                    event.stop_event()
                    return
                provider_available_hint = _get_event_extra(event, "_gp_judge_provider_available", None)
                if provider_available_hint is None:
                    provider_available = await self._has_judge_provider(event)
                else:
                    provider_available = bool(provider_available_hint)
                if not provider_available:
                    logger.info("[group_participation] cold group has no judge provider, staying silent")
                    event.stop_event()
                    return
                decision = {
                    "reply": True,
                    "confidence": 0.0,
                    "reason": "cold_group_fallback",
                    "technical_failure": True,
                }
                logger.info("[group_participation] cold group judge failed, using fallback reply")
            judge_passed = (
                decision.get("reply") is True
                and decision.get("confidence", 0.0) >= CONFIDENCE_THRESHOLD
            )
            if not cold and not judge_passed:
                logger.info("[group_participation] judge declined, staying silent")
                event.stop_event()
                return
            guard = await self._allow_by_guard_result(event.unified_msg_origin, bypass_cooldown=cold)
            if not guard.get("allowed", False):
                event.stop_event()
                return
            over_limit = bool(guard.get("over_limit", False))
            plan = build_reply_plan(cold=cold, over_limit=over_limit)
            await self._wait_reply_interval(plan["reply_interval_seconds"])
            effective = dict(decision)
            effective.update(
                {
                    "reply": True,
                    "cold": bool(cold),
                    "over_limit": bool(over_limit),
                    "forced_cold": bool(cold and not judge_passed),
                    "judge_fallback": bool(decision.get("technical_failure", False)),
                    "cooldown_exempted": bool(guard.get("cooldown_exempted", False)),
                    "judge_reply": decision.get("reply"),
                    "judge_confidence": decision.get("confidence"),
                    "thinking_level": plan["thinking_level"],
                    "judge_caution": plan["judge_caution"],
                    "reply_interval_seconds": plan["reply_interval_seconds"],
                }
            )
            # Let AstrBot's normal LLM stage build the formal reply with the current persona,
            # provider, conversation history and session rules. Judge uses "[图片]" only as a
            # placeholder; never rewrite event.messages/message_str so the original image segment
            # reaches the formal model.
            event.set_extra("group_participation_decision", effective)
            event.set_extra("group_participation_reply_plan", plan)
            event.set_extra("group_participation_guard", guard)
            event.set_extra("group_participation_thinking_level", plan["thinking_level"])
            event.is_at_or_wake_command = True
            event.is_wake = True
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            # Any failure degrades to silence and never logs message content.
            logger.info(f"[group_participation] silent on error: {type(exc).__name__}")
            event.stop_event()

    async def _judge_provider(self, event, judge_provider_id: str):
        if judge_provider_id:
            try:
                prov = await self.context.provider_manager.get_provider_by_id(judge_provider_id)
                if prov is not None:
                    return prov
            except Exception:
                pass
        try:
            return await self.context.get_using_provider_async(umo=event.unified_msg_origin)
        except Exception:
            return None

    async def _current_group_history(self, event) -> str:
        """Reads only the current group UMO's conversation history (never another UMO)."""
        try:
            manager = getattr(self.context, "conversation_manager", None)
            if manager is None:
                return ""
            umo = event.unified_msg_origin
            cid = await manager.get_curr_conversation_id(umo)
            if not cid:
                return ""
            conversation = await manager.get_conversation(umo, cid)
            history = getattr(conversation, "history", None) if conversation is not None else None
            if not isinstance(history, list):
                return ""
            lines = []
            for item in history[-6:]:
                if not isinstance(item, dict):
                    continue
                role = item.get("role")
                if role not in ("user", "assistant"):
                    continue
                content = item.get("content")
                if isinstance(content, list):
                    content = " ".join(
                        str(part.get("text", ""))
                        for part in content
                        if isinstance(part, dict) and part.get("type") == "text"
                    )
                text = str(content or "").strip().replace("\n", " ")
                if text:
                    lines.append(f"{role}: {text[:300]}")
            return "\n".join(lines[-6:])
        except Exception:
            return ""

    async def _has_judge_provider(self, event) -> bool:
        try:
            rule = SETTINGS.rule(event.unified_msg_origin)
            return await self._judge_provider(event, rule["judge_provider_id"]) is not None
        except Exception:
            return False

    async def _judge(self, event):
        text = _extract_human_text(event)
        if not text:
            return None
        rule = SETTINGS.rule(event.unified_msg_origin)
        provider = await self._judge_provider(event, rule["judge_provider_id"])
        _set_event_extra(event, "_gp_judge_provider_available", provider is not None)
        if provider is None:
            logger.info("[group_participation] judge provider unavailable, staying silent")
            return None
        sender = _event_sender_name(event) or _event_sender_id(event)
        history = await self._current_group_history(event)
        over_limit = self._over_limit_preview(event.unified_msg_origin)
        system_prompt = JUDGE_SYSTEM_PROMPT
        if over_limit:
            system_prompt = JUDGE_SYSTEM_PROMPT + "\n" + JUDGE_CAUTION_APPEND
        prompt = (
            f"当前群 UMO: {event.unified_msg_origin}\n"
            f"当前群最近上下文（仅此群，禁止引用其他群或私聊）:\n{history or '（无）'}\n"
            f"机器人QQ: {_event_self_id(event)}\n"
            f"发送者: {sender}\n"
            f"群消息: {text[:MAX_MESSAGE_CHARS]}\n"
            "只输出 JSON："
        )
        try:
            try:
                response = await asyncio.wait_for(
                    provider.text_chat(
                        prompt=prompt,
                        system_prompt=system_prompt,
                        contexts=[],
                        temperature=0.0,
                        max_tokens=160,
                    ),
                    timeout=JUDGE_TIMEOUT_SECONDS,
                )
            except TypeError:
                response = await asyncio.wait_for(
                    provider.text_chat(
                        prompt=prompt,
                        system_prompt=system_prompt,
                        contexts=[],
                    ),
                    timeout=JUDGE_TIMEOUT_SECONDS,
                )
            data = _parse_decision(getattr(response, "completion_text", "") or "")
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            logger.info(f"[group_participation] judge failed, staying silent: {type(exc).__name__}")
            return None
        if not data:
            logger.info("[group_participation] judge parse failed, staying silent")
            return None
        return data

    @filter.on_llm_request()
    async def apply_group_thinking_policy(self, event, req):
        try:
            plan = _get_event_extra(event, "group_participation_reply_plan")
            if not isinstance(plan, dict):
                return
            level = plan.get("thinking_level", BASE_THINKING_LEVEL)
            instruction = THINKING_PROMPT_HIGH if level == "high" else THINKING_PROMPT_MEDIUM
            decision = _get_event_extra(event, "group_participation_decision")
            cold = isinstance(decision, dict) and (
                decision.get("forced_cold") is True or decision.get("cold") is True
            )
            current = getattr(req, "system_prompt", "") or ""
            if instruction.strip() not in current:
                current = (current + "\n\n" + instruction).strip()
            if cold and COLD_FALLBACK_PROMPT.strip() not in current:
                current = (current + "\n\n" + COLD_FALLBACK_PROMPT).strip()
            req.system_prompt = current
        except Exception as exc:
            logger.info(f"[group_participation] thinking policy skipped: {type(exc).__name__}")

    def _load_state(self):
        try:
            if STATE_PATH.is_file() and STATE_PATH.stat().st_size <= 2 * 1024 * 1024:
                raw = json.loads(STATE_PATH.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    return {str(k): v for k, v in raw.items() if isinstance(v, list)}
        except Exception:
            pass
        return {}

    def _save_state(self):
        try:
            STATE_PATH.parent.mkdir(parents=True, exist_ok=True)
            tmp = STATE_PATH.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._state, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, STATE_PATH)
        except Exception:
            pass

    def _load_activity(self):
        path = _activity_state_path()
        try:
            if path.is_file() and path.stat().st_size <= 2 * 1024 * 1024:
                raw = json.loads(path.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    return {str(k): v for k, v in raw.items() if isinstance(v, list)}
        except Exception:
            pass
        return {}

    def _save_activity(self):
        try:
            path = _activity_state_path()
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._activity, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, path)
        except Exception:
            pass

    def _recent_activity_times(self, umo: str, now: float):
        raw = self._activity.get(umo, [])
        if not isinstance(raw, list):
            return []
        return [
            t for t in raw
            if isinstance(t, (int, float))
            and now - COLD_WINDOW_SECONDS < t <= now + 60
        ]

    def _recent_human_text_count(self, umo: str, now: float = None) -> int:
        return len(self._recent_activity_times(umo, time.time() if now is None else now))

    def _is_cold_group(self, umo: str, now: float = None) -> bool:
        return self._recent_human_text_count(umo, now) <= COLD_GROUP_MAX_HUMAN_MESSAGES

    async def _record_human_message(self, event, now: float = None) -> bool:
        if not _event_is_human_text(event):
            return False
        if bool(_get_event_extra(event, "_gp_activity_recorded", False)):
            return False
        async with self._activity_lock:
            if bool(_get_event_extra(event, "_gp_activity_recorded", False)):
                return False
            umo = event.unified_msg_origin
            stamp = time.time() if now is None else now
            times = self._recent_activity_times(umo, stamp)
            times.append(stamp)
            self._activity[umo] = times
            self._save_activity()
            _set_event_extra(event, "_gp_activity_recorded", True)
            return True

    async def _is_cold_group_and_record(self, event, now: float = None) -> bool:
        stamp = time.time() if now is None else now
        async with self._activity_lock:
            umo = event.unified_msg_origin
            times = self._recent_activity_times(umo, stamp)
            cold = len(times) <= COLD_GROUP_MAX_HUMAN_MESSAGES
            already_recorded = bool(_get_event_extra(event, "_gp_activity_recorded", False))
            if not already_recorded and _event_is_human_text(event):
                times.append(stamp)
                self._activity[umo] = times
                self._save_activity()
                _set_event_extra(event, "_gp_activity_recorded", True)
            else:
                self._activity[umo] = times
            return cold

    def _over_limit_preview(self, umo: str) -> bool:
        rule = SETTINGS.rule(umo)
        limit = rule["hourly_limit"]
        if limit <= 0:
            return False
        now = time.time()
        raw = self._state.get(umo, [])
        if not isinstance(raw, list):
            return False
        times = [t for t in raw if isinstance(t, (int, float)) and now - 3600 < t <= now + 60]
        return len(times) >= limit

    async def _wait_reply_interval(self, seconds: float) -> None:
        if seconds and seconds > 0:
            await asyncio.sleep(seconds)

    async def _allow_by_guard_result(self, umo: str, bypass_cooldown: bool = False) -> dict:
        rule = SETTINGS.rule(umo)
        limit = rule["hourly_limit"]
        cooldown = rule["cooldown_seconds"]
        async with self._state_lock:
            now = time.time()
            raw = self._state.get(umo, [])
            times = [t for t in raw if isinstance(t, (int, float)) and now - 3600 < t <= now + 60]
            over_limit = bool(limit > 0 and len(times) >= limit)
            cooldown_would_block = bool(cooldown > 0 and times and now - max(times) < cooldown)
            cooldown_blocked = bool(cooldown_would_block and not bypass_cooldown)
            if cooldown_blocked:
                self._state[umo] = times
                self._save_state()
                return {
                    "allowed": False,
                    "over_limit": over_limit,
                    "count_before": len(times),
                    "count_after": len(times),
                    "limit": limit,
                    "cooldown_blocked": True,
                    "cooldown_exempted": False,
                }
            times.append(now)
            self._state[umo] = times
            self._save_state()
            return {
                "allowed": True,
                "over_limit": over_limit,
                "count_before": len(times) - 1,
                "count_after": len(times),
                "limit": limit,
                "cooldown_blocked": False,
                "cooldown_exempted": bool(cooldown_would_block and bypass_cooldown),
            }

    async def _allow_by_guard(self, umo: str, bypass_cooldown: bool = False) -> bool:
        result = await self._allow_by_guard_result(umo, bypass_cooldown=bypass_cooldown)
        return bool(result.get("allowed", False))
