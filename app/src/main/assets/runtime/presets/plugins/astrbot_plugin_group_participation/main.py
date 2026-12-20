"""群聊「智能参与」插件：先判断是否该接话，再决定是否进入正常 LLM 回复。

- 默认所有群聊启用智能参与；可在 App「聊天设置」中按群关闭（仅@回复）。
- 未 @ 的群消息先调用一次结构化 JSON 判断（默认沉默）；失败/超时/解析异常一律沉默。
- 判断通过后按群检查冷却与每小时上限（仅防失控兜底），通过才唤醒正常 LLM 管线。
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

JUDGE_SYSTEM_PROMPT = """你是群聊消息的「是否接话」判断器，只判断机器人是否应当回复刚收到的这条群聊消息。
必须严格遵守：
1. 默认沉默，reply=false。只有消息明确在叫机器人、直接向机器人提问/请求帮助，或机器人能自然接上这句话时才 reply=true。
2. 不要因为消息有趣、热闹或提到相关话题就接话；不要主动发起话题、问候、续聊或评价。
3. 闲聊、对其他人说话、表情/图片/广告/无意义内容一律 reply=false。
4. 只允许参考下方给出的“当前群”上下文；不得读取、引用或猜测其他群或任何好友私聊的内容。即使同一用户在群里发言，也不能提及其私聊信息，不能生成“你私下说过/你之前告诉我”之类句子。
5. 只输出一个 JSON 对象，不要 Markdown、代码块或任何额外解释：
{"reply": true 或 false, "confidence": 0到1的小数, "reason": "不超过20字的原因"}
6. 不确定时一律 reply=false，confidence 不要虚高。"""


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
                # @ / wake prefix uses AstrBot's normal pipeline.
                return False
            text = (getattr(event, "message_str", "") or "").strip()
            if not text:
                return False
            return SETTINGS.rule(event.unified_msg_origin)["mode"] == "smart"
        except Exception:
            return False


class GroupParticipation(Star):
    def __init__(self, context: Context):
        super().__init__(context)
        GroupParticipationFilter.plugin = self
        self._state_lock = asyncio.Lock()
        self._state = self._load_state()

    @filter.event_message_type(filter.EventMessageType.GROUP_MESSAGE)
    @filter.custom_filter(GroupParticipationFilter)
    async def smart_group_gate(self, event):
        try:
            decision = await self._judge(event)
            if not decision:
                event.stop_event()
                return
            if not await self._allow_by_guard(event.unified_msg_origin):
                event.stop_event()
                return
            # Let AstrBot's normal LLM stage build the formal reply with the current persona,
            # provider, conversation history and session rules.
            event.is_at_or_wake_command = True
            event.is_wake = True
            event.set_extra("group_participation_decision", decision)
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

    async def _judge(self, event):
        text = (getattr(event, "message_str", "") or "").strip()
        if not text:
            return None
        rule = SETTINGS.rule(event.unified_msg_origin)
        provider = await self._judge_provider(event, rule["judge_provider_id"])
        if provider is None:
            return None
        sender = ""
        try:
            sender = str(event.get_sender_name() or event.get_sender_id() or "")[:80]
        except Exception:
            sender = ""
        history = await self._current_group_history(event)
        prompt = (
            f"当前群 UMO: {event.unified_msg_origin}\n"
            f"当前群最近上下文（仅此群，禁止引用其他群或私聊）:\n{history or '（无）'}\n"
            f"机器人QQ: {event.get_self_id()}\n"
            f"发送者: {sender}\n"
            f"群消息: {text[:MAX_MESSAGE_CHARS]}\n"
            "只输出 JSON："
        )
        try:
            try:
                response = await asyncio.wait_for(
                    provider.text_chat(
                        prompt=prompt,
                        system_prompt=JUDGE_SYSTEM_PROMPT,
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
                        system_prompt=JUDGE_SYSTEM_PROMPT,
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
        if not data or data["reply"] is not True:
            return None
        if data["confidence"] < CONFIDENCE_THRESHOLD:
            return None
        return data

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

    async def _allow_by_guard(self, umo: str) -> bool:
        rule = SETTINGS.rule(umo)
        limit = rule["hourly_limit"]
        cooldown = rule["cooldown_seconds"]
        async with self._state_lock:
            now = time.time()
            raw = self._state.get(umo, [])
            times = [t for t in raw if isinstance(t, (int, float)) and now - 3600 < t <= now + 60]
            if cooldown > 0 and times and now - max(times) < cooldown:
                self._state[umo] = times
                self._save_state()
                return False
            if limit > 0 and len(times) >= limit:
                self._state[umo] = times
                self._save_state()
                return False
            times.append(now)
            self._state[umo] = times
            self._save_state()
            return True
