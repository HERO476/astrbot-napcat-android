"""Behavior tests that execute the bundled AI safety guard plugin directly."""
import asyncio
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from astrbot_stubs import load_plugin  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
GUARD_PATH = ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_ai_safety_guard/main.py"


class FakeTool:
    def __init__(self, name):
        self.name = name


class FakeToolSet:
    def __init__(self, names, remove_raises=False, remove_noop=False):
        self._tools = [FakeTool(name) for name in names]
        self.remove_raises = remove_raises
        self.remove_noop = remove_noop
        self.removed = []

    @property
    def tools(self):
        return list(self._tools)

    def remove_tool(self, name):
        if self.remove_raises:
            raise RuntimeError("cannot remove")
        self.removed.append(name)
        if self.remove_noop:
            return
        self._tools = [tool for tool in self._tools if tool.name != name]


class BrokenToolSet:
    @property
    def tools(self):
        raise RuntimeError("unexpected tools shape")


class FakeRequest:
    def __init__(self, tool_set, system_prompt="base prompt"):
        self.func_tool = tool_set
        self.system_prompt = system_prompt


class AiSafetyGuardBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.mod = load_plugin(GUARD_PATH, "ai_safety_guard_under_test")
        self.guard = self.mod.AiSafetyGuard(context=object())

    def test_keeps_only_web_search_and_kb_tools(self):
        names = [
            "web_search_tavily",
            "astr_kb_search",
            "astrbot_execute_shell",
            "astrbot_execute_python",
            "write_file",
            "android_device",
            "future_task",
            "send_message_to_user",
            "mcp_custom_tool",
        ]
        tool_set = FakeToolSet(names)
        req = FakeRequest(tool_set, system_prompt="original")
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        remaining = [tool.name for tool in req.func_tool.tools]
        self.assertEqual(remaining, ["web_search_tavily", "astr_kb_search"])
        self.assertEqual(
            set(tool_set.removed),
            {
                "astrbot_execute_shell", "astrbot_execute_python", "write_file", "android_device",
                "future_task", "send_message_to_user", "mcp_custom_tool",
            },
        )
        self.assertIn("隐私硬边界", req.system_prompt)
        self.assertIn("不得读取", req.system_prompt)
        # Calling twice is idempotent for the privacy prompt.
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        self.assertEqual(req.system_prompt.count("隐私硬边界"), 1)

    def test_fails_closed_when_removal_or_parsing_fails(self):
        # remove_tool raises
        req = FakeRequest(FakeToolSet(["web_search_tavily", "astrbot_execute_shell"], remove_raises=True))
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        self.assertIsNone(req.func_tool)

        # remove_tool silently does nothing (dangerous tool remains)
        req = FakeRequest(FakeToolSet(["web_search_tavily", "write_file"], remove_noop=True))
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        self.assertIsNone(req.func_tool)

        # malformed tools property raising an exception
        req = FakeRequest(BrokenToolSet())
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        self.assertIsNone(req.func_tool)
        self.assertIn("隐私硬边界", req.system_prompt)

        # no toolset is fine; privacy prompt still injected
        req = FakeRequest(None, system_prompt="")
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        self.assertIsNone(req.func_tool)
        self.assertIn("隐私硬边界", req.system_prompt)

        # allowed-only toolset stays intact
        req = FakeRequest(FakeToolSet(["web_search_tavily", "astr_kb_search"]))
        asyncio.run(self.guard.strip_dangerous_tools(None, req))
        self.assertEqual([t.name for t in req.func_tool.tools], ["web_search_tavily", "astr_kb_search"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
