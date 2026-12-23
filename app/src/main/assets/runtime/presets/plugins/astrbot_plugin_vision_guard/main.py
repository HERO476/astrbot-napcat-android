"""看图能力守卫：把原始图片保留给视觉模型；非视觉模型收到图片时明确提示。

- 不修改 event.messages / message_str，原图段继续交给 AstrBot 正常 LLM 阶段；
- 通过 provider 的 modalities（或 cmd_config provider 清单）判断是否支持图片；
- 缺少 modalities 的模型按“不支持图片”处理（预置模型默认不假设支持），
  在 LLM 请求提示中明确要求回复“当前模型不支持图片”，避免静默忽略。
"""
import re

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

UNSUPPORTED_MARKER = "[图片能力提示]"
UNSUPPORTED_PROMPT = (
    "[图片能力提示] 当前模型不支持图片：用户刚发来了图片。"
    "请直接、明确地回复“当前模型不支持图片”，不要假装看到了图片内容，也不要静默忽略；"
    "可简短提醒用户在 App 的 AI 页面编辑该模型并开启「支持图片」后再试。"
)

_STRICT_IMAGE_TOKEN_RE = re.compile(r"^(?:\[图片\]|\[CQ:image(?:,[^\]]*)?\])$", re.IGNORECASE)
_IMAGE_TYPES = frozenset({"image", "picture", "img"})
_MFACE_TYPES = frozenset({
    "mface", "marketface", "market_face", "face", "emoji", "bface", "superface", "sticker",
})


def _event_messages(event):
    try:
        getter = getattr(event, "get_messages", None)
        if callable(getter):
            messages = getter()
            if isinstance(messages, (list, tuple)):
                return list(messages)
    except Exception:
        pass
    try:
        messages = getattr(event, "messages", None)
        if isinstance(messages, (list, tuple)):
            return list(messages)
    except Exception:
        pass
    return []


def _component_visual_kind(component):
    try:
        if isinstance(component, dict):
            ctype = str(component.get("type", "")).strip().lower()
            if ctype in _IMAGE_TYPES:
                return "image"
            if ctype in _MFACE_TYPES:
                return "mface"
            return None
        ctype = getattr(component, "type", None)
        name = getattr(ctype, "name", None) or getattr(ctype, "value", None) or str(ctype or "")
        lower = str(name).strip().lower()
        cls = type(component).__name__.lower()
        if lower in _IMAGE_TYPES or cls in ("image", "imagecomponent"):
            return "image"
        if (
            lower in _MFACE_TYPES
            or any(token in lower for token in ("mface", "marketface", "face", "emoji"))
            or cls in ("face", "mface", "marketface")
        ):
            return "mface"
        return None
    except Exception:
        return None


def _component_plain_text(component) -> str:
    try:
        if isinstance(component, dict):
            lower = str(component.get("type", "")).strip().lower()
            if lower in ("plain", "text", "str"):
                data = component.get("data")
                if isinstance(data, dict):
                    return str(data.get("text", "") or "")
                return str(component.get("text", "") or "")
            return ""
        ctype = getattr(component, "type", None)
        name = getattr(ctype, "name", None) or getattr(ctype, "value", None) or str(ctype or "")
        lower = str(name).strip().lower()
        if lower in ("plain", "text", "str"):
            return str(getattr(component, "text", "") or "")
        if hasattr(component, "text") and not any(
            hasattr(component, attr) for attr in ("file", "qq", "url", "message_str")
        ):
            return str(getattr(component, "text", "") or "")
    except Exception:
        pass
    return ""


def event_has_image(event) -> bool:
    messages = _event_messages(event)
    if messages:
        for component in messages:
            if _component_visual_kind(component) == "image":
                return True
        # Raw placeholder fallback is strict whole-text only: never substring-match docs/logs.
        parts = []
        for component in messages:
            if _component_visual_kind(component) is not None:
                continue
            piece = _component_plain_text(component)
            if piece:
                parts.append(piece)
        combined = "".join(parts).strip()
        return bool(combined and _STRICT_IMAGE_TOKEN_RE.fullmatch(combined))
    raw = str(getattr(event, "message_str", "") or "").strip()
    return bool(raw and _STRICT_IMAGE_TOKEN_RE.fullmatch(raw))


def _as_modalities(value):
    if isinstance(value, (list, tuple)):
        items = [str(item).strip().lower() for item in value if str(item).strip()]
        return items or None
    if isinstance(value, str):
        items = [item.strip().lower() for item in value.split(",") if item.strip()]
        return items or None
    return None


def _provider_config_dicts(provider):
    dicts = []
    if isinstance(provider, dict):
        dicts.append(provider)
    if provider is not None:
        for attr in ("provider_config", "config", "meta"):
            try:
                value = getattr(provider, attr, None)
                if callable(value):
                    try:
                        value = value()
                    except Exception:
                        value = None
                if isinstance(value, dict):
                    dicts.append(value)
            except Exception:
                pass
    return dicts


def _provider_identity(provider, dicts):
    ids = set()
    models = set()
    for source in [provider] + dicts:
        if source is None:
            continue
        if isinstance(source, dict):
            for key in ("id", "provider_id", "provider_config_id"):
                value = source.get(key)
                if isinstance(value, str) and value.strip():
                    ids.add(value.strip())
            for key in ("model", "model_name"):
                value = source.get(key)
                if isinstance(value, str) and value.strip():
                    models.add(value.strip())
        else:
            for key in ("id", "provider_id", "provider_config_id", "model", "model_name"):
                try:
                    value = getattr(source, key, None)
                except Exception:
                    value = None
                if isinstance(value, str) and value.strip():
                    (models if "model" in key else ids).add(value.strip())
    return ids, models


def _modalities_from_provider(provider, dicts):
    for source in dicts:
        if "modalities" in source:
            modalities = _as_modalities(source.get("modalities"))
            if modalities is not None:
                return modalities
        for nested_key in ("provider_config", "meta", "config"):
            nested = source.get(nested_key)
            if isinstance(nested, dict) and "modalities" in nested:
                modalities = _as_modalities(nested.get("modalities"))
                if modalities is not None:
                    return modalities
    if provider is not None:
        try:
            modalities = _as_modalities(getattr(provider, "modalities", None))
            if modalities is not None:
                return modalities
        except Exception:
            pass
    return None


def _config_dict(context):
    try:
        getter = getattr(context, "get_config", None)
        if not callable(getter):
            return None
        value = getter()
        if callable(value):
            value = value()
        return value if isinstance(value, dict) else None
    except Exception:
        return None


async def _current_provider(context, event):
    for method_name in ("get_using_provider_async", "get_using_provider"):
        getter = getattr(context, method_name, None)
        if not callable(getter):
            continue
        try:
            result = getter(umo=getattr(event, "unified_msg_origin", None))
            if hasattr(result, "__await__"):
                result = await result
            if result is not None:
                return result
        except Exception:
            continue
    return None


async def provider_image_mode(context, event) -> str:
    """Returns supported / unsupported / undeclared following AstrBot 4.29.3 modalities semantics.

    Missing / None / empty modalities means undeclared (AstrBot does not filter images); only an
    explicit non-empty list without "image" (e.g. ["text","tool_use"]) is unsupported.
    """
    provider = await _current_provider(context, event)
    dicts = _provider_config_dicts(provider)
    modalities = _modalities_from_provider(provider, dicts)
    if modalities is None:
        cfg = _config_dict(context)
        if cfg is not None:
            ids, models = _provider_identity(provider, dicts)
            entries = cfg.get("provider") or cfg.get("providers") or []
            matched = []
            if isinstance(entries, list):
                for entry in entries:
                    if not isinstance(entry, dict):
                        continue
                    entry_id = str(entry.get("id") or "").strip()
                    entry_model = str(entry.get("model") or "").strip()
                    if (entry_id and entry_id in ids) or (entry_model and entry_model in models):
                        matched.append(entry)
                if not matched:
                    settings = cfg.get("provider_settings")
                    default_id = ""
                    if isinstance(settings, dict):
                        default_id = str(settings.get("default_provider_id") or settings.get("provider_id") or "").strip()
                    if default_id and default_id in ids:
                        for entry in entries:
                            if isinstance(entry, dict) and str(entry.get("id") or "").strip() == default_id:
                                matched.append(entry)
                if not matched:
                    enabled = [entry for entry in entries if isinstance(entry, dict) and entry.get("enable") is True]
                    if len(enabled) == 1:
                        matched = enabled
            if len(matched) == 1:
                modalities = _as_modalities(matched[0].get("modalities"))
    if modalities is None:
        return "undeclared"
    return "supported" if "image" in modalities else "unsupported"


async def provider_supports_image(context, event) -> bool:
    return await provider_image_mode(context, event) == "supported"


def _set_event_extra(event, key, value):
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
    except Exception:
        pass


class VisionGuard(Star):
    def __init__(self, context: Context):
        super().__init__(context)

    @filter.on_llm_request()
    async def ensure_vision_capability(self, event, req):
        try:
            if not event_has_image(event):
                return
            mode = await provider_image_mode(self.context, event)
            if mode == "supported":
                _set_event_extra(event, "vision_image_understood", True)
                return
            if mode == "undeclared":
                # Match AstrBot semantics: missing/None/empty modalities does not filter images.
                _set_event_extra(event, "vision_undeclared", True)
                return
            _set_event_extra(event, "vision_unsupported", True)
            current = getattr(req, "system_prompt", "") or ""
            if UNSUPPORTED_MARKER not in current:
                req.system_prompt = (current + "\n\n" + UNSUPPORTED_PROMPT).strip()
        except Exception as exc:
            logger.info(f"[vision_guard] skipped: {type(exc).__name__}")
