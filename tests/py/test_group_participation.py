"""Behavior tests that execute the bundled group-participation plugin directly."""
import asyncio
import json
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent))
from astrbot_stubs import load_plugin  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_PATH = ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_group_participation/main.py"

GROUP_UMO = "napcat:GroupMessage:20001"
GROUP2_UMO = "napcat:GroupMessage:20002"
FRIEND_UMO = "napcat:FriendMessage:10001"
PRIVATE_SECRET = "银行卡尾号8888"
GROUP_FACT = "周五晚上开黑"


class FakeEvent:
    def __init__(self, umo=GROUP_UMO, text="今晚开黑吗", private=False, at_or_wake=False):
        self.unified_msg_origin = umo
        self.message_str = text
        self._private = private
        self.is_at_or_wake_command = at_or_wake
        self.is_wake = False
        self.stopped = False
        self.extras = {}

    def is_private_chat(self):
        return self._private

    def stop_event(self):
        self.stopped = True

    def set_extra(self, key, value):
        self.extras[key] = value

    def get_sender_name(self):
        return "群友B"

    def get_sender_id(self):
        return "30003"

    def get_self_id(self):
        return "10000"


class FakeProvider:
    def __init__(self, text='{"reply": true, "confidence": 0.95, "reason": "在叫我"}', delay=0.0, error=None):
        self.text = text
        self.delay = delay
        self.error = error
        self.calls = []

    async def text_chat(self, **kwargs):
        self.calls.append(kwargs)
        if self.delay:
            await asyncio.sleep(self.delay)
        if self.error:
            raise self.error
        return SimpleNamespace(completion_text=self.text)


class FakeConversationManager:
    def __init__(self):
        self.conversations = {
            GROUP_UMO: {
                "cid": "group-cid",
                "conversation": SimpleNamespace(history=[
                    {"role": "user", "content": GROUP_FACT},
                    {"role": "assistant", "content": "好的，晚点一起"},
                ]),
            },
            FRIEND_UMO: {
                "cid": "friend-cid",
                "conversation": SimpleNamespace(history=[
                    {"role": "user", "content": f"我的{PRIVATE_SECRET}"},
                ]),
            },
        }
        self.calls = []

    async def get_curr_conversation_id(self, umo):
        self.calls.append(("get_curr", umo))
        entry = self.conversations.get(umo)
        return entry["cid"] if entry else None

    async def get_conversation(self, umo, cid):
        self.calls.append(("get_conv", umo, cid))
        entry = self.conversations.get(umo)
        return entry["conversation"] if entry and entry["cid"] == cid else None


class FakeProviderManager:
    def __init__(self, provider=None):
        self.provider = provider

    async def get_provider_by_id(self, provider_id):
        return self.provider


class FakeContext:
    def __init__(self, provider=None):
        self.provider = provider
        self.conversation_manager = FakeConversationManager()
        self.provider_manager = FakeProviderManager(provider)
        self.outgoing = []
        self.provider_umo = []

    async def get_using_provider_async(self, umo=None):
        self.provider_umo.append(umo)
        return self.provider

    async def send_message(self, *args, **kwargs):
        self.outgoing.append((args, kwargs))
        raise AssertionError("proactive send_message must never be called")


def write_settings(root: Path, groups=None, judge_provider_id=""):
    doc = {"schema": 1, "groups": groups or {}, "judge_provider_id": judge_provider_id}
    path = root / "group-participation.json"
    path.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")
    return path


class GroupParticipationBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.mod = load_plugin(PLUGIN_PATH, "group_participation_under_test")
        self.settings_path = write_settings(self.root)
        self.mod.SETTINGS_PATH = self.settings_path
        self.mod.STATE_PATH = self.root / "state.json"
        self.mod.SETTINGS = self.mod._SettingsStore()
        self.mod.SETTINGS_PATH = self.settings_path
        self.mod.JUDGE_TIMEOUT_SECONDS = 0.5
        self.mod.CONFIDENCE_THRESHOLD = 0.65

    def tearDown(self):
        self.tmp.cleanup()

    def make_plugin(self, provider):
        context = FakeContext(provider)
        plugin = self.mod.GroupParticipation(context)
        return plugin, context

    def test_private_fact_never_enters_group_prompt(self):
        provider = FakeProvider()
        plugin, context = self.make_plugin(provider)
        event = FakeEvent(text="今晚开黑吗")
        asyncio.run(plugin.smart_group_gate(event))

        self.assertFalse(event.stopped)
        self.assertTrue(event.is_at_or_wake_command)
        self.assertTrue(event.is_wake)
        self.assertEqual(1, len(provider.calls))
        prompt = provider.calls[0]["prompt"]
        system_prompt = provider.calls[0]["system_prompt"]
        self.assertIn(GROUP_FACT, prompt)
        self.assertIn(GROUP_UMO, prompt)
        self.assertIn("禁止引用其他群或私聊", prompt)
        self.assertNotIn(PRIVATE_SECRET, prompt)
        self.assertNotIn("8888", prompt)
        self.assertIn("不得读取", system_prompt)
        # Only the current group UMO is read from conversation storage.
        used_umos = {call[1] for call in context.conversation_manager.calls}
        self.assertEqual({GROUP_UMO}, used_umos)
        self.assertNotIn(FRIEND_UMO, used_umos)
        self.assertEqual(context.outgoing, [])

    def test_non_json_missing_fields_low_confidence_are_silent(self):
        cases = [
            ("non-json", "我觉得可以聊"),
            ("empty-json", "{}"),
            ("missing-confidence", '{"reply": true, "reason": "x"}'),
            ("missing-reply", '{"confidence": 0.99, "reason": "x"}'),
            ("confidence-wrong-type", '{"reply": true, "confidence": "high"}'),
            ("low-confidence", '{"reply": true, "confidence": 0.64, "reason": "x"}'),
            ("reply-false", '{"reply": false, "confidence": 0.99, "reason": "x"}'),
        ]
        for name, text in cases:
            with self.subTest(name=name):
                provider = FakeProvider(text=text)
                plugin, context = self.make_plugin(provider)
                event = FakeEvent(text="随便聊聊")
                asyncio.run(plugin.smart_group_gate(event))
                self.assertTrue(event.stopped, name)
                self.assertFalse(event.is_at_or_wake_command, name)
                self.assertEqual(context.outgoing, [], name)
                # A failed/low-confidence judge never consumes the hourly/cooldown guard.
                self.assertEqual(plugin._state, {}, name)

        # Threshold boundary: 0.65 passes, 0.6499 is silent.
        boundary_pass = FakeProvider(text='{"reply": true, "confidence": 0.65, "reason": "ok"}')
        plugin, _ = self.make_plugin(boundary_pass)
        event = FakeEvent(text="叫我一下")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        boundary_fail = FakeProvider(text='{"reply": true, "confidence": 0.6499, "reason": "ok"}')
        plugin, _ = self.make_plugin(boundary_fail)
        event = FakeEvent(text="叫我一下")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)

    def test_timeout_provider_error_empty_message_are_silent(self):
        # Timeout
        self.mod.JUDGE_TIMEOUT_SECONDS = 0.05
        provider = FakeProvider(delay=0.4)
        plugin, context = self.make_plugin(provider)
        event = FakeEvent(text="超时测试")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)
        self.assertFalse(event.is_at_or_wake_command)
        self.assertEqual(context.outgoing, [])

        # Provider exception
        self.mod.JUDGE_TIMEOUT_SECONDS = 0.5
        provider = FakeProvider(error=RuntimeError("boom"))
        plugin, _ = self.make_plugin(provider)
        event = FakeEvent(text="异常测试")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)

        # Empty / whitespace message
        provider = FakeProvider()
        plugin, _ = self.make_plugin(provider)
        event = FakeEvent(text="   ")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)
        self.assertEqual(len(provider.calls), 0)

        # Provider unavailable
        plugin, _ = self.make_plugin(None)
        event = FakeEvent(text="没有模型")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)

    def test_judge_runs_before_guard_and_limits_are_per_umo(self):
        # 1) Order: judge must run before guard; failed judge never calls guard.
        calls = []
        provider = FakeProvider()
        plugin, _ = self.make_plugin(provider)

        async def failing_judge(event):
            calls.append("judge-fail")
            return None

        async def spy_guard(umo):
            calls.append(("guard", umo))
            return True

        plugin._judge = failing_judge
        plugin._allow_by_guard = spy_guard
        event = FakeEvent(text="不通过判断")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)
        self.assertEqual(calls, ["judge-fail"])

        calls.clear()

        async def passing_judge(event):
            calls.append("judge-pass")
            return {"reply": True, "confidence": 0.9, "reason": "ok"}

        plugin._judge = passing_judge
        event = FakeEvent(text="通过判断")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        self.assertEqual(calls, ["judge-pass", ("guard", GROUP_UMO)])

        # 2) Per-UMO quota independence with real guard implementation.
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 1, "cooldown_seconds": 0},
            GROUP2_UMO: {"mode": "smart", "hourly_limit": 1, "cooldown_seconds": 0},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        plugin, _ = self.make_plugin(FakeProvider())
        self.assertTrue(asyncio.run(plugin._allow_by_guard(GROUP_UMO)))
        self.assertFalse(asyncio.run(plugin._allow_by_guard(GROUP_UMO)))
        self.assertTrue(asyncio.run(plugin._allow_by_guard(GROUP2_UMO)))
        self.assertEqual(set(plugin._state.keys()), {GROUP_UMO, GROUP2_UMO})

        # 3) Cooldown also only guards after judge pass.
        self.mod.STATE_PATH.unlink(missing_ok=True)
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 0, "cooldown_seconds": 60},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        plugin, _ = self.make_plugin(FakeProvider(text='{"reply": true, "confidence": 0.99, "reason": "ok"}'))
        event1 = FakeEvent(text="第一条")
        asyncio.run(plugin.smart_group_gate(event1))
        self.assertFalse(event1.stopped)
        event2 = FakeEvent(text="第二条")
        asyncio.run(plugin.smart_group_gate(event2))
        self.assertTrue(event2.stopped)

    def test_filter_skips_at_private_and_never_sends_proactively(self):
        provider = FakeProvider()
        plugin, context = self.make_plugin(provider)
        filt = self.mod.GroupParticipationFilter()
        self.assertTrue(filt.filter(FakeEvent(text="普通群消息"), None))
        self.assertFalse(filt.filter(FakeEvent(text="普通群消息", private=True), None))
        self.assertFalse(filt.filter(FakeEvent(text="普通群消息", at_or_wake=True), None))
        self.assertFalse(filt.filter(FakeEvent(text="   "), None))

        write_settings(self.root, groups={GROUP_UMO: {"mode": "mention_only"}})
        self.mod.SETTINGS = self.mod._SettingsStore()
        self.assertFalse(filt.filter(FakeEvent(text="仅@模式"), None))

        # Only the group message handler is decorated; no proactive/scheduled handler exists.
        self.assertEqual(getattr(self.mod.GroupParticipation.smart_group_gate, "_event_message_type", None), "GROUP_MESSAGE")
        handler_names = [
            name for name in dir(self.mod.GroupParticipation)
            if any(word in name.lower() for word in ("proactive", "greet", "schedule", "initiate", "send_"))
        ]
        self.assertEqual(handler_names, [])
        self.assertFalse(hasattr(plugin, "_send_message"))

        # A passing gate only wakes the normal pipeline; it never sends an outgoing message itself.
        write_settings(self.root)
        self.mod.SETTINGS = self.mod._SettingsStore()
        event = FakeEvent(text="叫我")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        self.assertTrue(event.is_at_or_wake_command)
        self.assertEqual(len(provider.calls), 1)
        self.assertEqual(context.outgoing, [])


if __name__ == "__main__":
    unittest.main(verbosity=2)
