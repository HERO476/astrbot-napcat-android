"""日常聊天风格层：统一降低 QQ 回复的客服腔/模板腔。

- on_llm_request：按私聊/群聊追加轻量说话风格约束，保留原有人格性格、称呼和边界；
  并记录当前用户是否明确要求步骤/清单。
- on_decorating_result：发送前对 LLM 文本做轻量后处理，去掉 Markdown 标题/列表/加粗和
  纯客服句/句末服务语；用户明确要步骤/清单时保留编号与换行，普通闲聊再口语化清理；
  不截断、不删改事实、不碰代码块和非 LLM 消息。
"""
import re

from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

CHAT_STYLE_MARKER = "【日常聊天风格】"

BANNED_PHRASES = (
    "首先",
    "其次",
    "总之",
    "综上所述",
    "希望这些对你有帮助",
    "希望对你有所帮助",
    "希望对你有帮助",
    "作为一个 AI",
    "作为一个AI",
    "作为一个人工智能",
    "作为 AI 助手",
    "作为AI助手",
)

CHAT_STYLE_COMMON_PROMPT = f"""{CHAT_STYLE_MARKER}（只调整说话方式，保持原有人格的性格、称呼和边界）
- 像熟人日常聊天：短句为主，口语自然，像在手机上打字；允许停顿、语气词和轻微不完整。
- 对方问得短就短回，先接住眼前这句；不要每次都总结、说教、给建议或追问。
- 优先级是先完成对方当前任务和格式要求，再用人格语气表达；人格只改变措辞，不改变事实、安全、隐私和专业边界。
- 承接当前对话里已经确认的信息，不重复自我介绍、固定开场白或示例原句，也不假装拥有没有提供的经历。
- 对方说得不完整时先回应已知部分，只有缺少条件确实会影响回答时才追问一个关键问题。
- 不写“首先、其次、最后、总之、综上所述”这类连接词，不写“希望这些对你有帮助”“作为一个 AI”这类客服套话。
- 不列 Markdown 标题、编号列表、项目符号，不用加粗排版；除非对方明确要求列清单、分步骤或整理资料，再用简洁的几句话说明。
- 不堆 emoji 或颜文字；一次最多留一个自然的话头。
- 自然不等于冒犯、油腻或黏人：保持人格原有分寸和边界。
- 不篡改事实、不编造信息；不知道就直说，需要展开时再把关键信息说清楚。"""

CHAT_STYLE_PRIVATE_PROMPT = (
    "- 当前是好友私聊：默认回 1 到 3 句，能一句说清就不说两句；"
    "只有对方认真提问或明确需要说明时再展开。"
)

CHAT_STYLE_GROUP_PROMPT = (
    "- 当前是群聊：比私聊更短，默认 1 到 2 句，像在群里顺口接一句；"
    "不抢话、不长篇解释，不追问隐私。"
)

CHAT_STYLE_STEPS_PROMPT = (
    "- 当前用户明确要步骤/清单：可以用简洁的编号分点并保持短句，"
    "保留必要的编号和换行，不加客服套话。"
)

CHAT_STYLE_FORMAT_PROMPT = (
    "- 当前用户要求代码、命令、JSON、表格或保留格式：优先保持语法、字段名和原有换行，"
    "不要把技术内容改成口语，也不要为了简短删掉必要符号。"
)

CHAT_STYLE_MODE_PROMPTS = {
    "greeting": "- 当前更像问候或确认在线：直接自然地接住即可，不自我介绍，不主动铺开一串话题。",
    "emotion": "- 当前更像情绪表达：先回应对方的感受，给陪伴或一个轻选择；不要急着分析、说教或连续追问。",
    "task": "- 当前是具体问题或任务：先交付能直接使用的答案，再补必要说明；用户指定格式时按指定格式来。",
    "urgent": "- 当前可能涉及安全、伤害、急救或强烈危机：收起玩笑和角色化表达，先确认当下安全，给出明确的下一步，必要时建议联系当地急救或可信任的人。",
    "thanks_goodbye": "- 当前更像感谢、告别或准备休息：简短回应就好，尊重对方结束对话，不借机挽留或追问。",
    "casual": "- 当前是普通闲聊：顺着这句话自然接一两句，不为了显得热情而硬找话题。",
}

_CONNECTOR_RE = re.compile(
    r"(^|[。！？!?；;\n])\s*(?:首先|其次|再次|最后|总之|综上所述|总的来说|总而言之)[，,、：:]\s*"
)

# 只匹配纯客服子句/句末服务语，按句子/子句边界匹配（fullmatch），不做全文字符串替换。
# 明确不包含「当然可以」「好的」「可以啊」等正常接话。
_BOILERPLATE_PATTERNS = (
    re.compile(r"希望(?:这些|以上|这个)?(?:内容|信息|回答)?(?:能)?对你有(?:所)?帮助"),
    re.compile(
        r"(?:如果|若)?(?:你)?(?:还)?有(?:其他|什么|任何)?(?:问题|疑问|需要)"
        r"(?:[，,\s]*(?:都|就)?(?:可以|欢迎)?\s*)?(?:请)?(?:随时|尽管)(?:来)?"
        r"(?:问我|告诉我|联系我|找我|跟我说|和我说|说一声|说|聊|发消息)"
        r"(?:就行|都可以|就好|即可)?(?:[哈呀哦呢吧啊~～])?"
    ),
    re.compile(
        r"(?:请)?(?:随时|尽管)(?:来)?(?:问我|告诉我|联系我|找我|跟我说|和我说|说一声|说|聊|发消息)"
        r"(?:就行|都可以|就好|即可)?(?:[哈呀哦呢吧啊~～])?"
    ),
    re.compile(r"很高兴(?:为您|为你)服务"),
    re.compile(r"请问还有什么(?:可以|能)帮(?:您|你)"),
)

_AI_REF = r"(?:AI\s*助手|人工智能|AI|智能助手|语言模型)"
_AI_SELF_REF_PATTERNS = (
    re.compile(rf"(?i)作为(?:一个|一名)?\s*{_AI_REF}(?:助手)?"),
    re.compile(rf"(?i)我(?:只|仅)?是(?:一个|一名)?\s*{_AI_REF}(?:助手)?"),
)
_AI_DISCLAIMER_PATTERNS = (
    re.compile(r"(?i)我(?:只是|只|仅|仅能|只能|只可以|仅可)(?:在)?(?:提供|给出|给)?(?:参考|一般性?(?:的)?(?:信息|建议|意见))"),
    re.compile(r"(?i)(?:以上|这些|此)?(?:内容|回答|信息)?(?:仅供|仅作|只是)参考(?:而已)?"),
    re.compile(r"(?i)我(?:不能|无法|不可以|没法)(?:替代|代替)(?:专业|医生|律师|专业人士|专业机构)(?:的)?(?:意见|建议|判断)?"),
    re.compile(r"(?i)(?:回答|内容)?(?:可能)?(?:会)?不(?:太|一定)?准确"),
    re.compile(r"(?i)我(?:可能)?(?:会)?出错"),
)
_AI_PURE_PATTERNS = _AI_SELF_REF_PATTERNS + _AI_DISCLAIMER_PATTERNS

_STEP_REQUEST_PATTERNS = (
    re.compile(r"(?:列|写|说|讲|给出|给个|给我|整理|发|来|要|生成|输出)[^。！？!?\n]{0,16}(?:步骤|清单|列表|流程)"),
    re.compile(r"(?:步骤|清单|列表|流程)[^。！？!?\n]{0,12}(?:列|写|整理|说|给|发)(?:一下|出来|下)?"),
    re.compile(r"(?:有哪些|有什么|是什么|是啥|具体|详细|详细点|具体点|看看|看下|看一下|说说|告诉我)[^。！？!?\n]{0,10}(?:步骤|清单|列表|流程)"),
    re.compile(r"(?:步骤|清单|列表|流程)[^。！？!?\n]{0,10}(?:是什么|是啥|有哪些|有什么|怎么|如何|呢|吗)"),
    re.compile(r"分步|按步骤|一步步|一步一步|逐步|step\s*by\s*step", re.I),
    re.compile(r"列出|列一下|列个|列成|清单|checklist", re.I),
)

_URGENT_MODE_RE = re.compile(
    r"自杀|自残|想死|不想活|割腕|跳楼|伤害自己|被打|家暴|报警|急救|呼吸困难|胸痛|中毒|失血|昏迷|救命|危险",
    re.I,
)
_EMOTION_MODE_RE = re.compile(
    r"难过|委屈|焦虑|害怕|生气|崩溃|压力|好累|累死|失眠|孤独|想哭|烦死|低落|不开心|郁闷|心情不好|撑不住",
    re.I,
)
_GREETING_MODE_RE = re.compile(
    r"^(?:在吗|在不在|早上好|早安|晚上好|晚安|你好|嗨|哈喽|有人吗|喂|hello|hi)[呀啊哦呢嘛～~!！。,.，\s]*$",
    re.I,
)
_GOODBYE_MODE_RE = re.compile(
    r"^(?:谢谢|感谢|多谢|拜拜|再见|晚安|先睡了?|下次聊|走了|告辞|辛苦了)[呀啊哦呢嘛～~!！。,.，\s]*$",
    re.I,
)
_GOODBYE_SIGNAL_RE = re.compile(r"谢谢|感谢|多谢|拜拜|再见|晚安|先睡|下次聊|走了|告辞|辛苦了", re.I)
_TASK_MODE_RE = re.compile(
    r"怎么|如何|为什么|为何|能不能|可以吗|帮我|请你|给我|需要|比较|推荐|解决|设置|安装|修复|检查|改成|写一个|列出|步骤|清单|\?|？",
    re.I,
)
_FORMAT_REQUEST_RE = re.compile(
    r"代码|脚本|命令|json|yaml|xml|sql|正则|markdown|表格|字段|配置文件|保留格式|原样|不要改格式|格式不变",
    re.I,
)

_HEADING_RE = re.compile(r"^#{1,6}\s+(.+)$")
_QUOTE_RE = re.compile(r"^>\s?(.*)$")
_BULLET_RE = re.compile(r"^[-*+•·]\s+(.+)$")
_NUMBERED_RE = re.compile(r"^(?:\d{1,2}[.)]\s+|\d{1,2}、\s*)(.+)$")
_PRESERVE_LIST_PREFIX_RE = re.compile(r"^(\s*)((?:[-*+•·]|\d{1,2}[.)]|\d{1,2}、))\s+(.+)$")
_INLINE_NUMBERED_ITEM_RE = re.compile(r"(?<![\dA-Za-z])(\d{1,2})(?:[.)]\s+|、\s*)(?=\S)")
_RULE_RE = re.compile(r"^(?:[-*_]\s*){3,}$")
_LINK_RE = re.compile(r"\[([^\]]+)\]\((https?://[^)\s]+)\)")
_TERMINAL_PUNCT = "。！？!?"


def is_group_event(event) -> bool:
    try:
        checker = getattr(event, "is_private_chat", None)
        if callable(checker):
            return not bool(checker())
    except Exception:
        pass
    umo = str(getattr(event, "unified_msg_origin", "") or "")
    return "GroupMessage" in umo or ":Group:" in umo


def _event_user_text(event) -> str:
    if event is None:
        return ""
    for attr in ("message_str", "message"):
        try:
            value = getattr(event, attr, None)
            if isinstance(value, str) and value.strip():
                return value
        except Exception:
            pass
    try:
        message_obj = getattr(event, "message_obj", None)
        value = getattr(message_obj, "message_str", None)
        if isinstance(value, str) and value.strip():
            return value
    except Exception:
        pass
    try:
        getter = getattr(event, "get_messages", None)
        if callable(getter):
            messages = getter()
            if isinstance(messages, (list, tuple)):
                parts = []
                for comp in messages:
                    if isinstance(comp, dict):
                        ctype = str(comp.get("type", "")).lower()
                        data = comp.get("data")
                        if ctype in ("plain", "text", "str") and isinstance(data, dict):
                            text = str(data.get("text", "") or "")
                            if text:
                                parts.append(text)
                    else:
                        name = type(comp).__name__
                        if name in ("Plain", "Text") or (
                            hasattr(comp, "text")
                            and not any(hasattr(comp, attr) for attr in ("file", "url", "qq", "message_str"))
                        ):
                            text = str(getattr(comp, "text", "") or "")
                            if text:
                                parts.append(text)
                if parts:
                    return " ".join(parts)
    except Exception:
        pass
    return ""


def wants_steps_or_list(event) -> bool:
    text = _event_user_text(event)
    if not text.strip():
        return False
    if re.search(r"(?:不要|别|不用|不需要|无需)[^。！？!?\n]{0,8}(?:步骤|清单|列表|分步)", text):
        return False
    return any(pattern.search(text) for pattern in _STEP_REQUEST_PATTERNS)


def classify_dialogue_mode(text: str) -> str:
    """Choose a small response-mode hint without sending extra user text to the model."""
    value = str(text or "").strip()
    if not value:
        return "casual"
    if _URGENT_MODE_RE.search(value):
        return "urgent"
    if _EMOTION_MODE_RE.search(value):
        return "emotion"
    if _GREETING_MODE_RE.fullmatch(value) and len(value) <= 24:
        return "greeting"
    if (
        _GOODBYE_MODE_RE.fullmatch(value)
        or (
            len(value) <= 24
            and _GOODBYE_SIGNAL_RE.search(value)
            and not _TASK_MODE_RE.search(value)
        )
    ):
        return "thanks_goodbye"
    if _TASK_MODE_RE.search(value):
        return "task"
    return "casual"


def dialogue_mode_for_event(event) -> str:
    return classify_dialogue_mode(_event_user_text(event))


def wants_formatting_or_code(event) -> bool:
    text = _event_user_text(event)
    return bool(text.strip() and _FORMAT_REQUEST_RE.search(text))


def _set_event_extra(event, key, value) -> None:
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


def _get_event_extra(event, key, default=None):
    try:
        getter = getattr(event, "get_extra", None)
        if callable(getter):
            try:
                return getter(key, default)
            except TypeError:
                return getter(key)
    except Exception:
        pass
    extras = getattr(event, "extras", None)
    if isinstance(extras, dict) and key in extras:
        return extras[key]
    return getattr(event, key, default)


def reply_length_hint(is_group: bool) -> str:
    return CHAT_STYLE_GROUP_PROMPT if is_group else CHAT_STYLE_PRIVATE_PROMPT


def build_chat_style_prompt(
    is_group: bool,
    wants_steps: bool = False,
    dialogue_mode: str = "casual",
    preserve_formatting: bool = False,
) -> str:
    lines = [
        CHAT_STYLE_COMMON_PROMPT,
        reply_length_hint(is_group),
        CHAT_STYLE_MODE_PROMPTS.get(dialogue_mode, CHAT_STYLE_MODE_PROMPTS["casual"]),
    ]
    if wants_steps:
        lines.append(CHAT_STYLE_STEPS_PROMPT)
    if preserve_formatting:
        lines.append(CHAT_STYLE_FORMAT_PROMPT)
    return "\n".join(lines)


def _clean_inline(text: str) -> str:
    line = text
    line = re.sub(r"\*\*(.+?)\*\*", r"\1", line)
    line = re.sub(r"__(.+?)__", r"\1", line)
    line = re.sub(r"`([^`\n]+)`", r"\1", line)
    line = _LINK_RE.sub(
        lambda m: m.group(1) if m.group(1) == m.group(2) else f"{m.group(1)}（{m.group(2)}）",
        line,
    )
    line = _CONNECTOR_RE.sub(r"\1", line)
    line = re.sub(r"[ \t]{2,}", " ", line)
    line = re.sub(r"^[，,、；;：:\s]+", "", line)
    line = re.sub(r"[，,、；;\s]+$", "", line)
    return line.strip()


def _normalize_for_match(fragment: str) -> str:
    core = fragment.strip().strip("“”\"'")
    core = re.sub(r"[。！!？?~～\s]+$", "", core).strip()
    return core


def _is_service_phrase(text: str) -> bool:
    core = _normalize_for_match(text)
    if not core:
        return False
    return any(pattern.fullmatch(core) for pattern in _BOILERPLATE_PATTERNS)


def _is_pure_ai_sentence(segment: str) -> bool:
    body, _terminal = _split_body_and_terminal(segment)
    clauses, _seps = _split_clause_parts(body)
    cores = [_normalize_for_match(clause) for clause in clauses if clause.strip()]
    if not cores:
        return False
    return all(
        any(pattern.fullmatch(core) for pattern in _AI_PURE_PATTERNS)
        for core in cores
    )


def _split_sentences(text: str):
    parts = []
    buf = []
    for ch in text:
        buf.append(ch)
        if ch in _TERMINAL_PUNCT:
            parts.append("".join(buf))
            buf = []
    if buf:
        parts.append("".join(buf))
    return parts


def _split_body_and_terminal(segment: str):
    stripped = segment.rstrip()
    match = re.search(r"[。！？!?~～]+$", stripped)
    terminal = match.group(0) if match else ""
    body = stripped[:-len(terminal)] if terminal else stripped
    return body, terminal


def _split_clause_parts(body: str):
    parts = re.split(r"([，,；;])", body)
    clauses = parts[0::2]
    seps = parts[1::2]
    return clauses, seps


def _strip_service_clauses(segment: str) -> str:
    stripped = segment.strip()
    if not stripped:
        return segment
    body, terminal = _split_body_and_terminal(stripped)
    clauses, seps = _split_clause_parts(body)
    if not clauses:
        return segment
    keep = [True] * len(clauses)
    changed = False
    index = 0
    while index < len(clauses):
        matched_end = None
        for end in range(len(clauses) - 1, index - 1, -1):
            candidate = "，".join(clauses[index:end + 1])
            if _is_service_phrase(candidate):
                matched_end = end
                break
        if matched_end is not None:
            for k in range(index, matched_end + 1):
                keep[k] = False
            changed = True
            index = matched_end + 1
        else:
            index += 1
    if not changed:
        return segment
    out = []
    for idx, clause in enumerate(clauses):
        if not keep[idx]:
            continue
        clause = clause.strip()
        if not clause:
            continue
        if out:
            sep = seps[idx - 1] if idx - 1 < len(seps) else "，"
            out.append(sep)
        out.append(clause)
    result = "".join(out).strip()
    if result and terminal:
        result += terminal
    return result


def _strip_service_sentences(line: str) -> str:
    if not line.strip():
        return line
    kept = []
    for segment in _split_sentences(line):
        if not segment.strip():
            kept.append(segment)
            continue
        if _is_pure_ai_sentence(segment):
            continue
        stripped_seg = _strip_service_clauses(segment)
        if not stripped_seg:
            continue
        if _is_pure_ai_sentence(stripped_seg):
            continue
        kept.append(stripped_seg)
    return re.sub(r"[ \t]{2,}", " ", "".join(kept)).strip()


def _split_inline_numbered(line: str):
    matches = list(_INLINE_NUMBERED_ITEM_RE.finditer(line))
    if len(matches) < 2:
        return [line]
    numbers = [int(match.group(1)) for match in matches]
    if numbers[0] != 1 or any(numbers[i] != numbers[i - 1] + 1 for i in range(1, len(numbers))):
        return [line]
    prefix = line[:matches[0].start()].strip()
    if prefix and not (
        prefix.endswith(("：", ":", "，", ",", "；", ";"))
        or any(word in prefix for word in ("步骤", "流程", "清单", "列表", "如下", "以下"))
    ):
        return [line]
    items = []
    for index, match in enumerate(matches):
        start = match.start()
        end = matches[index + 1].start() if index + 1 < len(matches) else len(line)
        item = line[start:end].strip()
        if item:
            items.append(item)
    return ([prefix] if prefix else []) + items


def clean_reply_text(
    text: str,
    preserve_lists: bool = False,
    preserve_formatting: bool = False,
) -> str:
    """Lightweight cleanup; keeps facts/code blocks, preserves lists when requested."""
    if not isinstance(text, str) or not text.strip():
        return text
    normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    if preserve_formatting:
        kept = []
        in_code = False
        for raw in normalized.split("\n"):
            if raw.strip().startswith("```"):
                in_code = not in_code
                kept.append(raw.rstrip())
            elif in_code:
                kept.append(raw.rstrip())
            else:
                cleaned = _strip_service_sentences(raw.rstrip())
                if cleaned or not raw.strip():
                    kept.append(cleaned)
        result = "\n".join(kept).strip()
        return re.sub(r"\n{3,}", "\n\n", result)
    out_lines = []
    list_items = []
    in_code = False

    def flush_list():
        if not list_items:
            return
        joined = "；".join(list_items)
        list_items.clear()
        if out_lines and out_lines[-1].strip() and out_lines[-1].rstrip().endswith(("：", ":")):
            out_lines[-1] = out_lines[-1].rstrip() + joined
        else:
            out_lines.append(joined)

    for raw in normalized.split("\n"):
        stripped = raw.strip()
        if stripped.startswith("```"):
            flush_list()
            in_code = not in_code
            out_lines.append(raw.rstrip())
            continue
        if in_code:
            out_lines.append(raw.rstrip())
            continue
        line = stripped
        if not line:
            flush_list()
            if out_lines and out_lines[-1] != "":
                out_lines.append("")
            continue
        if _RULE_RE.fullmatch(line):
            continue
        heading = _HEADING_RE.match(line)
        if heading:
            line = heading.group(1)
        quote = _QUOTE_RE.match(line)
        if quote:
            line = quote.group(1)
        for part in _split_inline_numbered(line):
            part = part.strip()
            if not part:
                continue
            if preserve_lists:
                list_match = _PRESERVE_LIST_PREFIX_RE.match(part)
                if list_match:
                    indent, marker, content = list_match.groups()
                    cleaned = _strip_service_sentences(_clean_inline(content))
                    if cleaned:
                        out_lines.append(f"{indent}{marker} {cleaned}")
                    continue
                cleaned = _strip_service_sentences(_clean_inline(part))
                if cleaned:
                    out_lines.append(cleaned)
                continue
            is_list = False
            bullet = _BULLET_RE.match(part)
            if bullet:
                is_list = True
                part = bullet.group(1)
            else:
                numbered = _NUMBERED_RE.match(part)
                if numbered:
                    is_list = True
                    part = numbered.group(1)
            cleaned = _strip_service_sentences(_clean_inline(part))
            if not cleaned:
                continue
            if is_list:
                list_items.append(cleaned)
            else:
                flush_list()
                out_lines.append(cleaned)
    flush_list()

    result_lines = []
    for line in out_lines:
        if line == "" and (not result_lines or result_lines[-1] == ""):
            continue
        result_lines.append(line)
    result = "\n".join(result_lines).strip()
    result = re.sub(r"\n{3,}", "\n\n", result)
    return result


def _plain_component_text(component):
    try:
        if type(component).__name__ == "Plain":
            return str(getattr(component, "text", "") or "")
        if isinstance(component, dict):
            ctype = str(component.get("type", "")).lower()
            data = component.get("data")
            if ctype in ("plain", "text") and isinstance(data, dict):
                return str(data.get("text", "") or "")
    except Exception:
        pass
    return None


class ChatStyle(Star):
    def __init__(self, context: Context):
        super().__init__(context)

    @filter.on_llm_request()
    async def inject_chat_style(self, event, req):
        try:
            wants_steps = wants_steps_or_list(event)
            dialogue_mode = dialogue_mode_for_event(event)
            preserve_formatting = wants_formatting_or_code(event)
            _set_event_extra(event, "chat_style_preserve_lists", wants_steps)
            _set_event_extra(event, "chat_style_dialogue_mode", dialogue_mode)
            _set_event_extra(event, "chat_style_preserve_formatting", preserve_formatting)
            current = getattr(req, "system_prompt", "") or ""
            if CHAT_STYLE_MARKER in current:
                return
            prompt = build_chat_style_prompt(
                is_group_event(event),
                wants_steps=wants_steps,
                dialogue_mode=dialogue_mode,
                preserve_formatting=preserve_formatting,
            )
            req.system_prompt = (current + "\n\n" + prompt).strip()
        except Exception as exc:
            logger.info(f"[chat_style] prompt skipped: {type(exc).__name__}")

    @filter.on_decorating_result()
    async def polish_reply(self, event):
        try:
            result = event.get_result()
            if result is None:
                return
            checker = getattr(result, "is_llm_result", None)
            if not callable(checker) or not checker():
                return
            chain = getattr(result, "chain", None)
            if not chain:
                return
            preserve = _get_event_extra(event, "chat_style_preserve_lists", None)
            if preserve is None:
                preserve = wants_steps_or_list(event)
            preserve_formatting = _get_event_extra(event, "chat_style_preserve_formatting", None)
            if preserve_formatting is None:
                preserve_formatting = wants_formatting_or_code(event)
            for component in chain:
                text = _plain_component_text(component)
                if text is None:
                    continue
                cleaned = clean_reply_text(
                    text,
                    preserve_lists=bool(preserve),
                    preserve_formatting=bool(preserve_formatting),
                )
                if cleaned and cleaned != text:
                    try:
                        component.text = cleaned
                    except Exception:
                        pass
        except Exception as exc:
            logger.info(f"[chat_style] decorate skipped: {type(exc).__name__}")
