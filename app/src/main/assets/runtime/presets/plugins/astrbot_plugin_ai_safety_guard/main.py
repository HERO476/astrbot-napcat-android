"""AI 安全默认拒绝：每次 LLM 请求前仅保留聊天/联网搜索/知识库读取工具。

无论 AstrBot 配置或第三方插件注册了什么工具，shell/代码执行、文件写入、设备控制、
应用安装、主动消息和定时任务工具都会被移除；第三方插件自身仍运行在 PRoot 中，需用户自负风险。
"""
from astrbot.api import logger
from astrbot.api.event import filter
from astrbot.api.star import Context, Star

PRIVACY_BOUNDARY_PROMPT = (
    "\n\n[隐私硬边界] 记忆与上下文严格按当前 UMO 隔离：只使用当前会话（私聊好友或当前群）的上下文，"
    "不得读取、引用、摘要或猜测其他群、其他好友或当前用户的私聊内容；群聊中不得说"
    "“你私下说过/你之前告诉我/我们私聊时”之类的话，也不得泄露任何私聊隐私。"
)

ALLOWED_TOOLS = frozenset(
    {
        "web_search_serpapi",
        "image_search_serpapi",
        "finance_search_serpapi",
        "scholar_search_serpapi",
        "web_search_tavily",
        "tavily_extract_web_page",
        "web_search_bocha",
        "web_search_brave",
        "web_search_firecrawl",
        "firecrawl_extract_web_page",
        "web_search_baidu",
        "web_search_exa",
        "exa_get_contents",
        "web_search_anysearch",
        "web_search_deepseek",
        "deepseek_fetch_web_page",
        "astr_kb_search",
    }
)


class AiSafetyGuard(Star):
    def __init__(self, context: Context):
        super().__init__(context)

    @filter.on_llm_request()
    async def strip_dangerous_tools(self, event, req):
        try:
            # Hard privacy boundary is always injected, never user-toggleable.
            try:
                prompt = getattr(req, "system_prompt", None) or ""
                if PRIVACY_BOUNDARY_PROMPT.strip() not in prompt:
                    req.system_prompt = prompt + PRIVACY_BOUNDARY_PROMPT
            except Exception:
                pass
            tool_set = getattr(req, "func_tool", None)
            if not tool_set:
                return
            tools = list(getattr(tool_set, "tools", []) or [])
            for tool in tools:
                name = str(getattr(tool, "name", "") or "")
                if name and name not in ALLOWED_TOOLS:
                    try:
                        tool_set.remove_tool(name)
                    except Exception:
                        pass
            remaining = list(getattr(tool_set, "tools", []) or [])
            if any(str(getattr(tool, "name", "") or "") not in ALLOWED_TOOLS for tool in remaining):
                # Fail closed: if removal failed, drop the whole tool set.
                req.func_tool = None
        except Exception as exc:
            logger.warning(f"[ai_safety_guard] failed to filter tools, dropping toolset: {type(exc).__name__}")
            try:
                req.func_tool = None
            except Exception:
                pass
