"""视频理解插件：把入站 Video 组件抽成临时 JPEG 帧交给视觉模型。

- 不修改 event.messages / message_str，原 Video 组件继续保留；
- ffprobe 取时长/分辨率，ffmpeg 均匀抽取 4–6 帧，最长边 768–960，JPEG；
- 帧通过 ImageURLPart.mark_as_temp() 追加到 req.extra_user_content_parts，
  不写入会话历史；所有 ffmpeg/ffprobe 调用均为异步子进程，不阻塞事件循环；
- 视频 ≤3 分钟、≤50MB；超限只取首帧；解码失败 fail-open 并明确提示；
- 模型明确不支持图片时只追加提示，不静默。
"""
import asyncio
import base64
import json
import os
import re
import shutil
import tempfile
import time
from pathlib import Path
from urllib.parse import unquote, urlparse

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

try:
    from astrbot.core.agent.message import ImageURLPart, TextPart
except Exception:  # pragma: no cover - production AstrBot always provides these
    class TextPart:
        def __init__(self, text=""):
            self.text = text
            self._no_save = False

        def mark_as_temp(self):
            self._no_save = True
            return self

    class ImageURLPart:
        class ImageURL:
            def __init__(self, url=""):
                self.url = url

        def __init__(self, image_url=None):
            if isinstance(image_url, str):
                image_url = self.ImageURL(url=image_url)
            self.image_url = image_url or self.ImageURL()
            self._no_save = False

        def mark_as_temp(self):
            self._no_save = True
            return self

VIDEO_MARKER = "[视频理解]"
VIDEO_UNSUPPORTED_MARKER = "[视频理解-图片能力提示]"
VIDEO_UNSUPPORTED_PROMPT = (
    "[视频理解-图片能力提示] 当前模型不支持图片：用户刚发来了视频，但无法附加视频帧。"
    "请直接、明确地回复“当前模型不支持图片，无法查看该视频”，不要假装看到了视频内容，也不要静默忽略；"
    "可简短提醒用户在 App 的 AI 页面编辑该模型并开启「支持图片」后再试。"
)

MAX_DURATION_SECONDS = 180.0
MAX_SIZE_BYTES = 50 * 1024 * 1024
MIN_FRAMES = 4
MAX_FRAMES = 6
MAX_EDGE = 896
MIN_EDGE = 768
JPEG_QUALITY = 5
FALLBACK_JPEG_QUALITY = 8
MAX_TOTAL_FRAME_BYTES = 1_500_000
MAX_VIDEOS_PER_MESSAGE = 1
MAX_CONCURRENT_VIDEOS = 2
FFPROBE_TIMEOUT_SECONDS = 10.0
FFMPEG_TIMEOUT_SECONDS = 25.0
VIDEO_TOTAL_TIMEOUT_SECONDS = 60.0
FFMPEG_BIN = "ffmpeg"
FFPROBE_BIN = "ffprobe"
VIDEO_PROCESSING_MARKER = Path("/persistent/manager/video-processing.json")

_STRICT_VIDEO_TOKEN_RE = re.compile(r"^(?:\[视频\]|\[CQ:video(?:,[^\]]*)?\])$", re.IGNORECASE)
_VIDEO_TYPES = frozenset({"video", "movie", "shortvideo"})


class VideoToolError(Exception):
    pass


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


def _component_kind(component):
    try:
        if isinstance(component, dict):
            ctype = str(component.get("type", "")).strip().lower()
            return "video" if ctype in _VIDEO_TYPES else None
        ctype = getattr(component, "type", None)
        name = getattr(ctype, "name", None) or getattr(ctype, "value", None) or str(ctype or "")
        lower = str(name).strip().lower()
        cls = type(component).__name__.lower()
        if lower in _VIDEO_TYPES or cls in ("video", "videocomponent"):
            return "video"
        return None
    except Exception:
        return None


def event_video_components(event):
    messages = _event_messages(event)
    if messages:
        return [component for component in messages if _component_kind(component) == "video"]
    raw = str(getattr(event, "message_str", "") or "").strip()
    if raw and _STRICT_VIDEO_TOKEN_RE.fullmatch(raw):
        return []
    return []


def event_has_video(event) -> bool:
    messages = _event_messages(event)
    if messages:
        return any(_component_kind(component) == "video" for component in messages)
    raw = str(getattr(event, "message_str", "") or "").strip()
    return bool(raw and _STRICT_VIDEO_TOKEN_RE.fullmatch(raw))


def frame_count_for_duration(duration: float) -> int:
    try:
        value = float(duration)
    except Exception:
        return MIN_FRAMES
    if value <= 10.0:
        return 4
    if value <= 45.0:
        return 5
    return 6


def frame_timestamps(duration: float, count: int):
    try:
        value = float(duration)
    except Exception:
        value = 0.0
    count = max(1, int(count))
    if value <= 0.0:
        return [0.0] * count
    last = max(0.0, value - 0.05)
    timestamps = []
    for index in range(count):
        stamp = value * (index + 1) / (count + 1)
        timestamps.append(round(min(max(0.0, stamp), last), 3))
    return timestamps


def scale_filter(max_edge: int = MAX_EDGE) -> str:
    edge = max(MIN_EDGE, min(960, int(max_edge)))
    return (
        f"scale=w='if(gte(iw,ih),min({edge},iw),-2)':"
        f"h='if(gte(iw,ih),-2,min({edge},ih))'"
    )


def build_ffprobe_args(input_path: str, binary: str = FFPROBE_BIN):
    return [
        binary,
        "-v", "error",
        "-select_streams", "v:0",
        "-show_entries", "format=duration,size:stream=width,height,duration",
        "-of", "json",
        str(input_path),
    ]


def build_ffmpeg_frame_args(
    input_path: str,
    output_path: str,
    timestamp: float,
    max_edge: int = MAX_EDGE,
    quality: int = JPEG_QUALITY,
    binary: str = FFMPEG_BIN,
):
    return [
        binary,
        "-nostdin",
        "-hide_banner",
        "-loglevel", "error",
        "-ss", f"{max(0.0, float(timestamp)):.3f}",
        "-i", str(input_path),
        "-frames:v", "1",
        "-vf", scale_filter(max_edge),
        "-q:v", str(max(2, min(31, int(quality)))),
        "-an",
        "-y",
        str(output_path),
    ]


def trim_frames_to_budget(frames, budget: int = MAX_TOTAL_FRAME_BYTES):
    selected = []
    total = 0
    for frame in frames or []:
        size = len(frame or b"")
        if selected and total + size > budget:
            break
        if not selected and size > budget:
            break
        selected.append(frame)
        total += size
    return selected


def _resolve_binary(name: str) -> str:
    found = shutil.which(name)
    if found:
        return found
    for candidate in (f"/usr/bin/{name}", f"/usr/local/bin/{name}"):
        if os.path.isfile(candidate) and os.access(candidate, os.X_OK):
            return candidate
    raise VideoToolError(f"{name} unavailable")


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


def _component_source_values(component):
    values = []
    if isinstance(component, dict):
        data = component.get("data") if isinstance(component.get("data"), dict) else component
        for key in ("path", "file", "url"):
            value = data.get(key)
            if isinstance(value, str) and value.strip():
                values.append(value.strip())
        return values
    for key in ("path", "file", "url"):
        try:
            value = getattr(component, key, None)
        except Exception:
            value = None
        if isinstance(value, str) and value.strip():
            values.append(value.strip())
    return values


def _local_path_from_value(value: str):
    if not value:
        return None
    if value.startswith("file://"):
        try:
            parsed = urlparse(value)
            candidate = unquote(parsed.path)
        except Exception:
            candidate = value[len("file://"):]
        return candidate if os.path.isfile(candidate) else None
    if value.startswith(("http://", "https://", "base64://", "data:")):
        return None
    try:
        if os.path.isfile(value):
            return os.path.abspath(value)
    except OSError:
        pass
    return None


def _component_file_size(component):
    try:
        if isinstance(component, dict):
            data = component.get("data") if isinstance(component.get("data"), dict) else component
            raw = data.get("file_size") or data.get("size")
        else:
            raw = getattr(component, "file_size", None) or getattr(component, "size", None)
        if isinstance(raw, bool):
            return 0
        return int(float(str(raw).strip())) if raw is not None and str(raw).strip() else 0
    except Exception:
        return 0


def _has_marker(req, marker: str) -> bool:
    try:
        parts = getattr(req, "extra_user_content_parts", None) or []
        for part in parts:
            if isinstance(part, dict):
                text = str(part.get("text", "") or "")
            else:
                text = str(getattr(part, "text", "") or "")
            if marker in text:
                return True
    except Exception:
        pass
    return False


def _append_temp_part(req, part):
    try:
        parts = getattr(req, "extra_user_content_parts", None)
        if not isinstance(parts, list):
            parts = []
            req.extra_user_content_parts = parts
        parts.append(part.mark_as_temp() if callable(getattr(part, "mark_as_temp", None)) else part)
    except Exception:
        pass


def _text_part(text: str):
    try:
        return TextPart(text=text).mark_as_temp()
    except Exception:
        return TextPart(text=text)


def _image_part(jpeg_bytes: bytes):
    encoded = base64.b64encode(jpeg_bytes).decode("ascii")
    url = f"data:image/jpeg;base64,{encoded}"
    try:
        return ImageURLPart(image_url=ImageURLPart.ImageURL(url=url)).mark_as_temp()
    except Exception:
        return ImageURLPart(image_url=url).mark_as_temp()


def _atomic_write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    os.replace(temporary, path)


def _is_astrbot_media_temp(path):
    try:
        value = Path(str(path))
        return (
            value.name.startswith("media_video_")
            and "temp" in value.parts
            and "astrbot" in value.parts
            and "data" in value.parts
        )
    except Exception:
        return False


def _remove_temp_media(path):
    if not path or not _is_astrbot_media_temp(path):
        return
    try:
        Path(str(path)).unlink(missing_ok=True)
    except Exception:
        pass


def _write_video_marker(active=1):
    try:
        _atomic_write_json(
            VIDEO_PROCESSING_MARKER,
            {"schema": 1, "updatedAt": int(time.time() * 1000), "active": max(1, int(active))},
        )
    except Exception:
        pass


def _clear_video_marker():
    try:
        VIDEO_PROCESSING_MARKER.unlink(missing_ok=True)
    except Exception:
        pass


def _oversize_notice(size, source, downloaded):
    megabytes = size / (1024 * 1024)
    limit = MAX_SIZE_BYTES // (1024 * 1024)
    if source == "声明大小":
        tail = "未下载视频"
    elif downloaded:
        tail = "已清理临时下载文件"
    else:
        tail = "已跳过处理"
    return _text_part(
        f"{VIDEO_MARKER} 视频超过 {limit}MB 限制（{source} {megabytes:.1f}MB），"
        f"已拒绝处理，{tail}；请如实告知当前无法查看该视频。"
    )


class VideoVision(Star):
    def __init__(self, context: Context):
        super().__init__(context)
        self._semaphore = asyncio.Semaphore(MAX_CONCURRENT_VIDEOS)
        self._marker_lock = asyncio.Lock()
        self._active_video_jobs = 0

    @filter.on_llm_request()
    async def attach_video_frames(self, event, req):
        try:
            if not event_has_video(event):
                return
            if _has_marker(req, VIDEO_MARKER) or _has_marker(req, VIDEO_UNSUPPORTED_MARKER):
                return
            components = event_video_components(event)
            if not components:
                _append_temp_part(
                    req,
                    _text_part(
                        VIDEO_MARKER + " 检测到视频占位符，但没有可读取的视频文件；"
                        "请如实告知当前无法查看该视频，不要假装看到了视频内容。"
                    ),
                )
                _set_event_extra(event, "video_vision_unavailable", True)
                return
            mode = await provider_image_mode(self.context, event)
            if mode == "unsupported":
                _append_temp_part(req, _text_part(VIDEO_UNSUPPORTED_PROMPT))
                _set_event_extra(event, "video_vision_unsupported", True)
                return
            async with self._semaphore:
                try:
                    self._active_video_jobs += 1
                    await self._sync_video_marker()
                    parts, frames_count = await asyncio.wait_for(
                        self._process_videos(components),
                        timeout=VIDEO_TOTAL_TIMEOUT_SECONDS,
                    )
                finally:
                    self._active_video_jobs = max(0, self._active_video_jobs - 1)
                    try:
                        await asyncio.shield(self._sync_video_marker())
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        pass
            for part in parts:
                _append_temp_part(req, part)
            _set_event_extra(event, "video_vision_processed", True)
            _set_event_extra(event, "video_vision_frames", frames_count)
        except asyncio.CancelledError:
            raise
        except asyncio.TimeoutError:
            logger.info("[video_vision] timeout, fail-open")
            _append_temp_part(
                req,
                _text_part(VIDEO_MARKER + " 视频处理超时，无法查看视频内容；请保留原消息并如实告知当前无法查看该视频。"),
            )
        except Exception as exc:
            logger.info(f"[video_vision] skipped: {type(exc).__name__}")

    async def _sync_video_marker(self):
        async with self._marker_lock:
            count = self._active_video_jobs
            if count <= 0:
                await asyncio.to_thread(_clear_video_marker)
            else:
                await asyncio.to_thread(_write_video_marker, count)

    async def _process_videos(self, components):
        parts = []
        total_frames = 0
        for index, component in enumerate(components):
            if index >= MAX_VIDEOS_PER_MESSAGE:
                break
            video_parts, count = await self._process_one_video(component, index)
            parts.extend(video_parts)
            total_frames += count
        if len(components) > MAX_VIDEOS_PER_MESSAGE:
            parts.append(_text_part(VIDEO_MARKER + " 同一条消息包含多个视频，仅处理第一个视频。"))
        return parts, total_frames

    async def _process_one_video(self, component, index: int):
        declared_size = _component_file_size(component)
        if declared_size > MAX_SIZE_BYTES:
            return [_oversize_notice(declared_size, "声明大小", downloaded=False)], 0
        source_path = None
        temp_media_path = None
        try:
            try:
                source_path, temp_media_path = await self._resolve_video_path(component)
            except asyncio.CancelledError:
                raise
            except Exception:
                source_path, temp_media_path = None, None
            if not source_path:
                sources = _component_source_values(component)
                has_url = any(str(value).lower().startswith(("http://", "https://")) for value in sources)
                has_token = any(
                    value
                    and not str(value).lower().startswith(("http://", "https://", "file://", "/"))
                    and not os.path.exists(value)
                    for value in sources
                )
                if has_token and not has_url:
                    return [
                        _text_part(
                            VIDEO_MARKER + " 视频 file 令牌无法读取且缺少可用 URL；"
                            "请重新发送视频或稍后重试，并如实告知当前无法查看该视频。"
                        )
                    ], 0
                return [
                    _text_part(
                        VIDEO_MARKER + " 无法读取视频文件（路径或 URL 不可用）；"
                        "请保留原消息并如实告知当前无法查看该视频。"
                    )
                ], 0
            try:
                stat_size = await asyncio.to_thread(lambda: os.path.getsize(source_path))
            except Exception:
                stat_size = 0
            # Actual size always wins over a smaller declared file_size: never continue
            # to ffprobe/frames when the resolved file is over the 50MB limit.
            if stat_size > MAX_SIZE_BYTES:
                return [_oversize_notice(stat_size, "实际大小", downloaded=temp_media_path is not None)], 0
            file_size = stat_size if stat_size > 0 else declared_size
            if file_size > MAX_SIZE_BYTES:
                return [_oversize_notice(file_size, "实际大小", downloaded=temp_media_path is not None)], 0
            try:
                meta = await self._probe_video(source_path)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                reason = str(exc)[:80] or type(exc).__name__
                return [
                    _text_part(
                        VIDEO_MARKER + f" 视频解码失败（{reason}），无法查看视频内容；"
                        "请保留原消息并如实告知当前无法查看该视频，不要假装看到了内容。"
                    )
                ], 0
            duration = float(meta.get("duration") or 0.0)
            width = int(meta.get("width") or 0)
            height = int(meta.get("height") or 0)
            if file_size <= 0:
                file_size = int(meta.get("size") or 0)
            over_duration = duration > MAX_DURATION_SECONDS
            if over_duration:
                timestamps = [0.0]
                note = f"视频超过限制，仅抽取首帧/封面（时长 {duration:.1f}s > {MAX_DURATION_SECONDS:.0f}s）"
            else:
                count = frame_count_for_duration(duration)
                timestamps = frame_timestamps(duration, count)
                note = f"按时间均匀抽取 {len(timestamps)} 帧"
            temp_dir = None
            try:
                temp_dir = await asyncio.to_thread(tempfile.mkdtemp, prefix="astrbot_video_")
                frames, edge, quality = await self._extract_frames(source_path, timestamps, temp_dir)
                total_bytes = sum(len(frame) for frame in frames)
                if total_bytes > MAX_TOTAL_FRAME_BYTES:
                    frames, edge, quality = await self._extract_frames(
                        source_path, timestamps, temp_dir, max_edge=MIN_EDGE, quality=FALLBACK_JPEG_QUALITY
                    )
                    total_bytes = sum(len(frame) for frame in frames)
                    note += "；已降质以满足帧负载上限"
                if total_bytes > MAX_TOTAL_FRAME_BYTES:
                    frames = trim_frames_to_budget(frames, MAX_TOTAL_FRAME_BYTES)
                    total_bytes = sum(len(frame) for frame in frames)
                if not frames:
                    return [
                        _text_part(VIDEO_MARKER + " 视频帧负载超出限制，未附加画面；请如实告知当前无法查看该视频。")
                    ], 0
                resolution = f"{width}x{height}" if width > 0 and height > 0 else "未知"
                metadata = (
                    f"{VIDEO_MARKER} 视频信息：时长 {duration:.1f}s，分辨率 {resolution}，"
                    f"大小 {file_size / (1024 * 1024):.2f}MB；{note}，最长边 {edge}px，JPEG，"
                    f"共 {len(frames)} 帧，总帧负载 {total_bytes / 1024:.0f}KB。"
                    "以下帧仅作为本轮临时图片，不写入会话历史；请结合视频画面和用户文字自然回复，不要提及抽帧或技术处理。"
                )
                image_parts = await asyncio.gather(
                    *(asyncio.to_thread(_image_part, frame) for frame in frames)
                )
                parts = [_text_part(metadata), *image_parts]
                return parts, len(frames)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                reason = str(exc)[:80] or type(exc).__name__
                return [
                    _text_part(
                        VIDEO_MARKER + f" 视频解码失败（{reason}），无法查看视频内容；"
                        "请保留原消息并如实告知当前无法查看该视频，不要假装看到了内容。"
                    )
                ], 0
            finally:
                if temp_dir:
                    try:
                        await asyncio.shield(asyncio.to_thread(shutil.rmtree, temp_dir, True))
                    except Exception:
                        pass
        finally:
            if temp_media_path:
                try:
                    await asyncio.shield(asyncio.to_thread(_remove_temp_media, temp_media_path))
                except Exception:
                    pass

    async def _resolve_video_path(self, component):
        converter = getattr(component, "convert_to_file_path", None)
        if callable(converter):
            try:
                result = converter()
                if hasattr(result, "__await__"):
                    result = await asyncio.wait_for(result, timeout=20.0)
                if isinstance(result, str) and os.path.isfile(result):
                    resolved = os.path.abspath(result)
                    return resolved, (resolved if _is_astrbot_media_temp(resolved) else None)
            except asyncio.CancelledError:
                raise
            except Exception:
                pass
        for value in _component_source_values(component):
            candidate = _local_path_from_value(value)
            if candidate:
                return candidate, None
        return None, None

    async def _probe_video(self, source_path):
        binary = await asyncio.to_thread(_resolve_binary, FFPROBE_BIN)
        args = build_ffprobe_args(source_path, binary)
        output = await self._run_command(args, FFPROBE_TIMEOUT_SECONDS)
        data = json.loads(output or "{}")
        streams = data.get("streams") or []
        stream = streams[0] if streams and isinstance(streams[0], dict) else {}
        fmt = data.get("format") if isinstance(data.get("format"), dict) else {}
        duration_raw = fmt.get("duration") or stream.get("duration") or 0
        try:
            duration = float(duration_raw)
        except Exception:
            duration = 0.0
        width = int(stream.get("width") or 0)
        height = int(stream.get("height") or 0)
        size = 0
        try:
            size = int(float(fmt.get("size") or 0))
        except Exception:
            size = 0
        if duration <= 0 and width <= 0 and height <= 0:
            raise VideoToolError("ffprobe returned no video stream")
        return {"duration": duration, "width": width, "height": height, "size": size}

    async def _extract_frames(self, source_path, timestamps, temp_dir, max_edge=MAX_EDGE, quality=JPEG_QUALITY):
        binary = await asyncio.to_thread(_resolve_binary, FFMPEG_BIN)
        frames = []
        for index, stamp in enumerate(timestamps):
            output_path = Path(temp_dir) / f"frame_{index:02d}.jpg"
            args = build_ffmpeg_frame_args(
                source_path, str(output_path), stamp, max_edge=max_edge, quality=quality, binary=binary
            )
            await self._run_command(args, FFMPEG_TIMEOUT_SECONDS)
            data = await asyncio.to_thread(lambda p=output_path: p.read_bytes() if p.is_file() else b"")
            if not data:
                raise VideoToolError("ffmpeg produced empty frame")
            frames.append(data)
        return frames, max_edge, quality

    async def _run_command(self, args, timeout):
        process = await asyncio.create_subprocess_exec(
            *args,
            stdin=asyncio.subprocess.DEVNULL,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        try:
            stdout, stderr = await asyncio.wait_for(process.communicate(), timeout=timeout)
        except asyncio.TimeoutError:
            await self._kill_process(process)
            raise VideoToolError("timeout")
        except asyncio.CancelledError:
            await self._kill_process(process)
            raise
        if process.returncode != 0:
            detail = (stderr or b"").decode("utf-8", errors="replace").strip().splitlines()
            raise VideoToolError(detail[-1][:120] if detail else f"exit {process.returncode}")
        return (stdout or b"").decode("utf-8", errors="replace")

    @staticmethod
    async def _kill_process(process):
        try:
            if process.returncode is None:
                process.kill()
                try:
                    await asyncio.wait_for(process.wait(), timeout=2.0)
                except Exception:
                    pass
        except Exception:
            pass
