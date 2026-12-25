"""Behavior tests that execute the bundled group-participation plugin directly."""
import asyncio
import json
import sys
import tempfile
import time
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
    def __init__(
        self,
        umo=GROUP_UMO,
        text="今晚开黑吗",
        private=False,
        at_or_wake=False,
        sender_id="30003",
        self_id="10000",
        sender_name="群友B",
        messages=None,
        is_system=False,
    ):
        self.unified_msg_origin = umo
        self.message_str = text
        self._private = private
        self.is_at_or_wake_command = at_or_wake
        self.is_wake = False
        self.stopped = False
        self.extras = {}
        self._sender_id = sender_id
        self._self_id = self_id
        self._sender_name = sender_name
        self._messages = messages
        self.is_system = is_system

    def is_private_chat(self):
        return self._private

    def stop_event(self):
        self.stopped = True

    def set_extra(self, key, value):
        self.extras[key] = value

    def get_extra(self, key=None, default=None):
        if key is None:
            return self.extras
        return self.extras.get(key, default)

    def get_messages(self):
        return list(self._messages) if self._messages is not None else []

    def get_sender_name(self):
        return self._sender_name

    def get_sender_id(self):
        return self._sender_id

    def get_self_id(self):
        return self._self_id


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


class CaptureLogger:
    def __init__(self):
        self.lines = []

    def info(self, *args, **kwargs):
        self.lines.append(" ".join(str(a) for a in args))

    def warning(self, *args, **kwargs):
        self.lines.append(" ".join(str(a) for a in args))

    def error(self, *args, **kwargs):
        self.lines.append(" ".join(str(a) for a in args))

    def debug(self, *args, **kwargs):
        self.lines.append(" ".join(str(a) for a in args))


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
        self.original_logger = self.mod.logger

    def tearDown(self):
        self.mod.logger = self.original_logger
        self.tmp.cleanup()

    def make_plugin(self, provider):
        context = FakeContext(provider)
        plugin = self.mod.GroupParticipation(context)
        recorded = []

        async def record_wait(seconds):
            recorded.append(seconds)

        plugin._recorded_intervals = recorded
        plugin._wait_reply_interval = record_wait
        return plugin, context

    def seed_activity(self, plugin, count, umo=GROUP_UMO, age_seconds=0.0):
        async def seed():
            now = time.time()
            for index in range(count):
                event = FakeEvent(umo=umo, text=f"历史消息{index}")
                await plugin._record_human_message(event, now=now - age_seconds - index * 0.01)

        asyncio.run(seed())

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
        # Malformed / missing-field decisions are technical parse failures: silent even in a cold group.
        parse_cases = [
            ("non-json", "我觉得可以聊"),
            ("empty-json", "{}"),
            ("missing-confidence", '{"reply": true, "reason": "x"}'),
            ("missing-reply", '{"confidence": 0.99, "reason": "x"}'),
            ("confidence-wrong-type", '{"reply": true, "confidence": "high"}'),
        ]
        for name, text in parse_cases:
            with self.subTest(name=name):
                provider = FakeProvider(text=text)
                plugin, context = self.make_plugin(provider)
                # Non-cold groups remain silent on malformed/missing judge decisions.
                self.seed_activity(plugin, 6)
                event = FakeEvent(text="随便聊聊")
                asyncio.run(plugin.smart_group_gate(event))
                self.assertTrue(event.stopped, name)
                self.assertFalse(event.is_at_or_wake_command, name)
                self.assertEqual(context.outgoing, [], name)
                self.assertEqual(plugin._state, {}, name)
                self.assertEqual(plugin._recorded_intervals, [], name)

        # Valid judge decisions that decline are silent in a non-cold group.
        for name, text in [
            ("low-confidence", '{"reply": true, "confidence": 0.64, "reason": "x"}'),
            ("reply-false", '{"reply": false, "confidence": 0.99, "reason": "x"}'),
        ]:
            with self.subTest(name=name):
                provider = FakeProvider(text=text)
                plugin, context = self.make_plugin(provider)
                self.seed_activity(plugin, 6)
                event = FakeEvent(text="随便聊聊")
                asyncio.run(plugin.smart_group_gate(event))
                self.assertTrue(event.stopped, name)
                self.assertFalse(event.is_at_or_wake_command, name)
                self.assertEqual(context.outgoing, [], name)
                self.assertEqual(plugin._state, {}, name)

        # Threshold boundary in a non-cold group: 0.65 passes, 0.6499 is silent.
        boundary_pass_provider = FakeProvider(text='{"reply": true, "confidence": 0.65, "reason": "ok"}')
        plugin, _ = self.make_plugin(boundary_pass_provider)
        self.seed_activity(plugin, 6)
        event = FakeEvent(text="叫我一下")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        boundary_fail_provider = FakeProvider(text='{"reply": true, "confidence": 0.6499, "reason": "ok"}')
        plugin, _ = self.make_plugin(boundary_fail_provider)
        self.seed_activity(plugin, 6)
        event = FakeEvent(text="叫我一下")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)

    def test_timeout_provider_error_empty_message_are_silent(self):
        # Non-cold group: timeout/provider error stays silent; cold fallback is tested separately.
        self.mod.JUDGE_TIMEOUT_SECONDS = 0.05
        provider = FakeProvider(delay=0.4)
        plugin, context = self.make_plugin(provider)
        self.seed_activity(plugin, 6)
        event = FakeEvent(text="超时测试")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)
        self.assertFalse(event.is_at_or_wake_command)
        self.assertEqual(context.outgoing, [])

        # Provider exception in non-cold group
        self.mod.JUDGE_TIMEOUT_SECONDS = 0.5
        provider = FakeProvider(error=RuntimeError("boom"))
        plugin, _ = self.make_plugin(provider)
        self.seed_activity(plugin, 6)
        event = FakeEvent(text="异常测试")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)

        # Empty / whitespace / pure emoji / mface message skipped without provider call.
        provider = FakeProvider()
        plugin, _ = self.make_plugin(provider)
        for text in ("   ", "[表情:12]", "😀😀"):
            event = FakeEvent(text=text)
            asyncio.run(plugin.smart_group_gate(event))
            self.assertTrue(event.stopped, text)
        self.assertEqual(len(provider.calls), 0)

        # Pure image enters judgment with [图片] placeholder (cold group forces reply);
        # original message components stay intact for the formal model.
        image_messages = [SimpleNamespace(type="Image", url="file:///tmp/a.jpg"), SimpleNamespace(type="Face", id=12)]
        image_event = FakeEvent(text="[图片]", messages=image_messages)
        asyncio.run(plugin.smart_group_gate(image_event))
        self.assertFalse(image_event.stopped)
        self.assertTrue(image_event.is_at_or_wake_command)
        self.assertEqual(1, len(provider.calls))
        self.assertIn("[图片]", provider.calls[0]["prompt"])
        self.assertEqual(2, len(image_event.get_messages()))

        # Provider unavailable: silent even in a cold group.
        plugin, _ = self.make_plugin(None)
        event = FakeEvent(text="没有模型")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)
        self.assertFalse(event.is_at_or_wake_command)

    def test_judge_runs_before_guard_and_limits_are_per_umo(self):
        # 1) Order: judge must run before guard; failed judge never calls guard.
        calls = []
        provider = FakeProvider()
        plugin, _ = self.make_plugin(provider)
        # Non-cold group: judge None/technical failure stays silent and must not call guard.
        self.seed_activity(plugin, 6)

        async def failing_judge(event):
            calls.append("judge-fail")
            return None

        async def spy_guard(umo, bypass_cooldown=False):
            calls.append(("guard", umo))
            return {"allowed": True, "over_limit": False, "cooldown_exempted": bool(bypass_cooldown)}

        plugin._judge = failing_judge
        plugin._allow_by_guard_result = spy_guard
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

        # 2) Hourly limit is a soft limit: never blocks, records per-UMO usage and escalates plan.
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 1, "cooldown_seconds": 0},
            GROUP2_UMO: {"mode": "smart", "hourly_limit": 1, "cooldown_seconds": 0},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        plugin, _ = self.make_plugin(FakeProvider())
        self.assertFalse(hasattr(plugin, "_last_guard"))
        first_guard = asyncio.run(plugin._allow_by_guard_result(GROUP_UMO))
        self.assertTrue(first_guard["allowed"])
        self.assertFalse(first_guard["over_limit"])
        self.assertTrue(asyncio.run(plugin._allow_by_guard(GROUP_UMO)))
        # Second call exceeds the soft limit but is still allowed (no hard stop).
        second_guard = asyncio.run(plugin._allow_by_guard_result(GROUP_UMO))
        self.assertTrue(second_guard["allowed"])
        self.assertTrue(second_guard["over_limit"])
        self.assertEqual(3, len(plugin._state[GROUP_UMO]))
        other_guard = asyncio.run(plugin._allow_by_guard_result(GROUP2_UMO))
        self.assertTrue(other_guard["allowed"])
        self.assertFalse(other_guard["over_limit"])
        self.assertEqual(set(plugin._state.keys()), {GROUP_UMO, GROUP2_UMO})
        self.assertEqual(len(plugin._state[GROUP_UMO]), 3)
        self.assertEqual(len(plugin._state[GROUP2_UMO]), 1)

        # 3) Cooldown remains an explicit fallback guard for non-cold groups.
        self.mod.STATE_PATH = self.root / "state_cooldown.json"
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 0, "cooldown_seconds": 60},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        plugin, _ = self.make_plugin(FakeProvider(text='{"reply": true, "confidence": 0.99, "reason": "ok"}'))
        self.seed_activity(plugin, 6)
        event1 = FakeEvent(text="第一条")
        asyncio.run(plugin.smart_group_gate(event1))
        self.assertFalse(event1.stopped)
        event2 = FakeEvent(text="第二条")
        asyncio.run(plugin.smart_group_gate(event2))
        self.assertTrue(event2.stopped)

    def test_cold_group_forces_reply_even_when_judge_returns_false(self):
        provider = FakeProvider(text='{"reply": false, "confidence": 0.99, "reason": "闲聊"}')
        plugin, context = self.make_plugin(provider)
        event = FakeEvent(text="大家好")
        asyncio.run(plugin.smart_group_gate(event))

        self.assertFalse(event.stopped)
        self.assertTrue(event.is_at_or_wake_command)
        self.assertTrue(event.is_wake)
        self.assertEqual(1, len(provider.calls))
        decision = event.extras["group_participation_decision"]
        plan = event.extras["group_participation_reply_plan"]
        self.assertTrue(decision["reply"])
        self.assertTrue(decision["cold"])
        self.assertTrue(decision["forced_cold"])
        self.assertFalse(decision["over_limit"])
        self.assertEqual("medium", decision["thinking_level"])
        self.assertEqual("medium", plan["thinking_level"])
        self.assertEqual(self.mod.COLD_REPLY_INTERVAL_SECONDS, plan["reply_interval_seconds"])
        self.assertEqual([plan["reply_interval_seconds"]], plugin._recorded_intervals)

        # LLM request hook applies at least medium thinking instruction.
        req = SimpleNamespace(system_prompt="基础提示词")
        asyncio.run(plugin.apply_group_thinking_policy(event, req))
        self.assertIn("中等思考强度", req.system_prompt)
        self.assertIn("不要敷衍", req.system_prompt)

        # Empty / pure emoji skipped even in cold group; pure image enters cold fallback reply.
        for text in ("", "   ", "[表情:12]", "😀😀"):
            skipped = FakeEvent(text=text)
            asyncio.run(plugin.smart_group_gate(skipped))
            self.assertTrue(skipped.stopped, text)
            self.assertFalse(skipped.is_at_or_wake_command, text)
        self.assertEqual(1, len(provider.calls))
        cold_image = FakeEvent(text="[图片]")
        asyncio.run(plugin.smart_group_gate(cold_image))
        self.assertFalse(cold_image.stopped)
        self.assertTrue(cold_image.is_at_or_wake_command)
        self.assertEqual(2, len(provider.calls))

        # Human text activity counting excludes bot, system and pure emoji; images count as activity.
        self.mod.STATE_PATH = self.root / "state_activity.json"
        activity_plugin, _ = self.make_plugin(FakeProvider())
        non_human = [
            FakeEvent(text="机器人自己", sender_id="10000"),
            FakeEvent(text="系统消息", is_system=True),
            FakeEvent(text="[表情:12]"),
            FakeEvent(text="😀😀"),
            FakeEvent(text=""),
            FakeEvent(text="私聊消息", umo=FRIEND_UMO, private=True),
        ]
        for item in non_human:
            asyncio.run(activity_plugin._record_human_message(item))
        self.assertEqual(0, activity_plugin._recent_human_text_count(GROUP_UMO))
        self.assertTrue(activity_plugin._is_cold_group(GROUP_UMO))

        # <=5 recent human text messages is cold; 6 is no longer cold; >15 min old messages are ignored.
        self.seed_activity(activity_plugin, 5, age_seconds=10)
        self.assertEqual(5, activity_plugin._recent_human_text_count(GROUP_UMO))
        self.assertTrue(activity_plugin._is_cold_group(GROUP_UMO))
        self.seed_activity(activity_plugin, 1, age_seconds=0)
        self.assertEqual(6, activity_plugin._recent_human_text_count(GROUP_UMO))
        self.assertFalse(activity_plugin._is_cold_group(GROUP_UMO))
        self.mod.STATE_PATH = self.root / "state_stale.json"
        stale_plugin, _ = self.make_plugin(FakeProvider())
        self.seed_activity(stale_plugin, 5, age_seconds=901)
        self.assertEqual(0, stale_plugin._recent_human_text_count(GROUP_UMO))
        self.assertTrue(stale_plugin._is_cold_group(GROUP_UMO))
        self.mod.STATE_PATH = self.root / "state_activity_image.json"
        image_plugin, _ = self.make_plugin(FakeProvider())
        image_activity = FakeEvent(text="[图片]")
        asyncio.run(image_plugin._record_human_message(image_activity))
        self.assertEqual(1, image_plugin._recent_human_text_count(GROUP_UMO))
        mface_activity = FakeEvent(text="", messages=[SimpleNamespace(type="Mface", id=7)])
        asyncio.run(image_plugin._record_human_message(mface_activity))
        self.assertEqual(1, image_plugin._recent_human_text_count(GROUP_UMO))

    def test_non_cold_group_judge_false_stays_silent(self):
        provider = FakeProvider(text='{"reply": false, "confidence": 0.95, "reason": "闲聊"}')
        plugin, context = self.make_plugin(provider)
        self.seed_activity(plugin, 6)
        self.assertFalse(plugin._is_cold_group(GROUP_UMO))
        event = FakeEvent(text="今天天气不错")
        asyncio.run(plugin.smart_group_gate(event))

        self.assertTrue(event.stopped)
        self.assertFalse(event.is_at_or_wake_command)
        self.assertFalse(event.is_wake)
        self.assertEqual(1, len(provider.calls))
        self.assertEqual(plugin._state, {})
        self.assertEqual(plugin._recorded_intervals, [])
        self.assertNotIn("group_participation_reply_plan", event.extras)
        self.assertEqual(context.outgoing, [])

    def test_hourly_limit_is_soft_and_escalates_thinking_and_interval(self):
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 1, "cooldown_seconds": 0},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        provider = FakeProvider(text='{"reply": true, "confidence": 0.95, "reason": "在叫我"}')
        plugin, _ = self.make_plugin(provider)

        first = FakeEvent(text="第一句")
        asyncio.run(plugin.smart_group_gate(first))
        self.assertFalse(first.stopped)
        first_plan = first.extras["group_participation_reply_plan"]
        self.assertFalse(first_plan["over_limit"])
        self.assertNotIn("软上限", provider.calls[0]["system_prompt"])

        # Second reply exceeds the soft limit: judge is more cautious, thinking/interval escalate,
        # but the reply is still allowed (not a hard stop).
        second = FakeEvent(text="第二句")
        asyncio.run(plugin.smart_group_gate(second))
        self.assertFalse(second.stopped)
        self.assertTrue(second.is_at_or_wake_command)
        self.assertTrue(second.is_wake)
        self.assertTrue(second.extras["group_participation_guard"]["over_limit"])
        self.assertEqual(2, len(plugin._state[GROUP_UMO]))
        second_plan = second.extras["group_participation_reply_plan"]
        second_decision = second.extras["group_participation_decision"]
        self.assertTrue(second_plan["over_limit"])
        self.assertTrue(second_decision["over_limit"])
        self.assertEqual("high", second_plan["thinking_level"])
        self.assertEqual("high", second_plan["judge_caution"])
        self.assertGreater(second_plan["reply_interval_seconds"], first_plan["reply_interval_seconds"])
        self.assertEqual(second_plan["reply_interval_seconds"], plugin._recorded_intervals[-1])
        self.assertGreater(second_plan["reply_interval_seconds"], self.mod.BASE_REPLY_INTERVAL_SECONDS)
        self.assertEqual(2, len(provider.calls))
        self.assertIn("软上限", provider.calls[1]["system_prompt"])
        self.assertIn("更谨慎", provider.calls[1]["system_prompt"])

        # LLM hook applies the stronger high-thinking instruction for the over-limit reply.
        req = SimpleNamespace(system_prompt="基础提示词")
        asyncio.run(plugin.apply_group_thinking_policy(second, req))
        self.assertIn("高思考强度", req.system_prompt)
        self.assertIn("谨慎", req.system_prompt)
        # Default hourly limit remains 30; 0 means unlimited soft limit.
        self.assertEqual(30, self.mod.DEFAULT_HOURLY_LIMIT)
        self.assertEqual(30, self.mod.SETTINGS.rule("napcat:GroupMessage:other")["hourly_limit"])

        # Non-cold group over the limit still replies when judge passes.
        plugin2, _ = self.make_plugin(FakeProvider(text='{"reply": true, "confidence": 0.95, "reason": "ok"}'))
        self.seed_activity(plugin2, 6)
        self.mod.STATE_PATH.unlink(missing_ok=True)
        async def seed_guard():
            plugin2._state[GROUP_UMO] = [time.time()]
        asyncio.run(seed_guard())
        non_cold = FakeEvent(text="上限后仍要回复")
        asyncio.run(plugin2.smart_group_gate(non_cold))
        self.assertFalse(non_cold.stopped)
        self.assertTrue(non_cold.is_at_or_wake_command)
        self.assertTrue(non_cold.extras["group_participation_reply_plan"]["over_limit"])

    def test_no_provider_cold_group_stays_silent_and_logs(self):
        capture = CaptureLogger()
        self.mod.logger = capture
        plugin, context = self.make_plugin(None)
        event = FakeEvent(text="没有模型时冷清群也不能回")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertTrue(event.stopped)
        self.assertFalse(event.is_at_or_wake_command)
        self.assertEqual(plugin._state, {})
        self.assertEqual(plugin._recorded_intervals, [])
        self.assertEqual(context.outgoing, [])
        self.assertTrue(any("provider unavailable" in line or "judge" in line for line in capture.lines))
        self.assertFalse(any("不能回" in line for line in capture.lines))

        # Cold + provider available: parse failure / provider exception log and fall back to reply.
        capture2 = CaptureLogger()
        self.mod.logger = capture2
        parse_plugin, _ = self.make_plugin(FakeProvider(text="not-json"))
        parse_event = FakeEvent(text="解析失败")
        asyncio.run(parse_plugin.smart_group_gate(parse_event))
        self.assertFalse(parse_event.stopped)
        self.assertTrue(parse_event.is_at_or_wake_command)
        self.assertTrue(parse_event.extras["group_participation_decision"]["judge_fallback"])
        self.assertTrue(any("parse failed" in line for line in capture2.lines))
        self.assertTrue(any("fallback reply" in line for line in capture2.lines))

        capture3 = CaptureLogger()
        self.mod.logger = capture3
        error_plugin, _ = self.make_plugin(FakeProvider(error=RuntimeError("upstream down")))
        error_event = FakeEvent(text="调用失败")
        asyncio.run(error_plugin.smart_group_gate(error_event))
        self.assertFalse(error_event.stopped)
        self.assertTrue(error_event.extras["group_participation_decision"]["judge_fallback"])
        self.assertTrue(any("judge failed, staying silent" in line for line in capture3.lines))
        self.assertTrue(any("fallback reply" in line for line in capture3.lines))
        self.assertFalse(any("调用失败" in line for line in capture3.lines))

    def test_cold_group_judge_technical_failure_still_replies(self):
        cases = [
            ("timeout", lambda: (FakeProvider(delay=0.4), 0.05)),
            ("non-json", lambda: (FakeProvider(text="not-json"), 0.5)),
            ("exception", lambda: (FakeProvider(error=RuntimeError("boom")), 0.5)),
        ]
        for name, factory in cases:
            with self.subTest(name=name):
                provider, timeout = factory()
                self.mod.STATE_PATH = self.root / f"state_cold_failure_{name}.json"
                self.mod.JUDGE_TIMEOUT_SECONDS = timeout
                capture = CaptureLogger()
                self.mod.logger = capture
                plugin, context = self.make_plugin(provider)
                event = FakeEvent(text="冷清群判断失败也要回")
                asyncio.run(plugin.smart_group_gate(event))

                self.assertFalse(event.stopped, name)
                self.assertTrue(event.is_at_or_wake_command, name)
                self.assertTrue(event.is_wake, name)
                decision = event.extras["group_participation_decision"]
                self.assertTrue(decision["reply"], name)
                self.assertEqual(0.0, decision["confidence"], name)
                self.assertTrue(decision["forced_cold"], name)
                self.assertTrue(decision["judge_fallback"], name)
                self.assertFalse(decision["over_limit"], name)
                self.assertEqual("medium", decision["thinking_level"], name)
                self.assertEqual(self.mod.COLD_REPLY_INTERVAL_SECONDS, decision["reply_interval_seconds"], name)
                self.assertEqual([self.mod.COLD_REPLY_INTERVAL_SECONDS], plugin._recorded_intervals, name)
                self.assertEqual(1, len(provider.calls), name)
                self.assertEqual(context.outgoing, [], name)
                self.assertTrue(any("staying silent" in line or "parse failed" in line for line in capture.lines), name)
                self.assertTrue(any("fallback reply" in line for line in capture.lines), name)
                self.assertFalse(any("冷清群判断失败也要回" in line for line in capture.lines), name)

        # Judge returns None even though a provider is available: cold fallback still replies.
        self.mod.JUDGE_TIMEOUT_SECONDS = 0.5
        self.mod.STATE_PATH = self.root / "state_cold_none_judge.json"
        capture = CaptureLogger()
        self.mod.logger = capture
        provider = FakeProvider()
        plugin, context = self.make_plugin(provider)

        async def none_judge(event):
            return None

        plugin._judge = none_judge
        event = FakeEvent(text="冷清群 judge 返回 None")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        self.assertTrue(event.is_at_or_wake_command)
        decision = event.extras["group_participation_decision"]
        self.assertTrue(decision["reply"])
        self.assertEqual(0.0, decision["confidence"])
        self.assertTrue(decision["forced_cold"])
        self.assertTrue(decision["judge_fallback"])
        self.assertEqual("medium", decision["thinking_level"])
        self.assertTrue(any("fallback reply" in line for line in capture.lines))

    def test_cold_group_exempts_cooldown(self):
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 0, "cooldown_seconds": 300},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        self.mod.STATE_PATH = self.root / "state_cold_cooldown.json"
        provider = FakeProvider(text='{"reply": false, "confidence": 0.99, "reason": "闲聊"}')
        plugin, _ = self.make_plugin(provider)

        async def seed_recent_reply():
            plugin._state[GROUP_UMO] = [time.time()]

        asyncio.run(seed_recent_reply())
        event1 = FakeEvent(text="冷清但冷却中第一条")
        asyncio.run(plugin.smart_group_gate(event1))
        self.assertFalse(event1.stopped)
        self.assertTrue(event1.is_at_or_wake_command)
        decision1 = event1.extras["group_participation_decision"]
        guard1 = event1.extras["group_participation_guard"]
        self.assertTrue(decision1["forced_cold"])
        self.assertTrue(decision1["cooldown_exempted"])
        self.assertTrue(guard1["allowed"])
        self.assertTrue(guard1["cooldown_exempted"])
        self.assertEqual(2, len(plugin._state[GROUP_UMO]))

        # Still cold and still inside cooldown: must remain allowed, never silently blocked by cooldown.
        event2 = FakeEvent(text="冷清但冷却中第二条")
        asyncio.run(plugin.smart_group_gate(event2))
        self.assertFalse(event2.stopped)
        self.assertTrue(event2.is_at_or_wake_command)
        self.assertTrue(event2.extras["group_participation_decision"]["cooldown_exempted"])
        self.assertTrue(event2.extras["group_participation_guard"]["cooldown_exempted"])
        self.assertEqual(3, len(plugin._state[GROUP_UMO]))

    def test_concurrent_groups_over_limit_isolated(self):
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 1, "cooldown_seconds": 0},
            GROUP2_UMO: {"mode": "smart", "hourly_limit": 30, "cooldown_seconds": 0},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        self.mod.STATE_PATH = self.root / "state_concurrent_groups.json"
        provider = FakeProvider(text='{"reply": true, "confidence": 0.95, "reason": "ok"}', delay=0.02)
        plugin, _ = self.make_plugin(provider)
        self.seed_activity(plugin, 6, umo=GROUP_UMO)
        self.seed_activity(plugin, 6, umo=GROUP2_UMO)

        async def run_both():
            plugin._state[GROUP_UMO] = [time.time()]  # already at soft limit (limit=1)
            plugin._state[GROUP2_UMO] = []  # not over limit (limit=30)
            event1 = FakeEvent(umo=GROUP_UMO, text="群一已超限")
            event2 = FakeEvent(umo=GROUP2_UMO, text="群二未超限")
            await asyncio.gather(plugin.smart_group_gate(event1), plugin.smart_group_gate(event2))
            return event1, event2

        event1, event2 = asyncio.run(run_both())
        self.assertFalse(event1.stopped)
        self.assertFalse(event2.stopped)
        self.assertFalse(hasattr(plugin, "_last_guard"))
        plan1 = event1.extras["group_participation_reply_plan"]
        plan2 = event2.extras["group_participation_reply_plan"]
        guard1 = event1.extras["group_participation_guard"]
        guard2 = event2.extras["group_participation_guard"]
        self.assertTrue(plan1["over_limit"])
        self.assertFalse(plan2["over_limit"])
        self.assertTrue(guard1["over_limit"])
        self.assertFalse(guard2["over_limit"])
        self.assertEqual("high", plan1["thinking_level"])
        self.assertEqual("medium", plan2["thinking_level"])
        self.assertGreater(plan1["reply_interval_seconds"], plan2["reply_interval_seconds"])
        self.assertEqual(2, len(plugin._state[GROUP_UMO]))
        self.assertEqual(1, len(plugin._state[GROUP2_UMO]))
        self.assertEqual(2, len(provider.calls))
        caution_calls = [call for call in provider.calls if "软上限" in call["system_prompt"]]
        normal_calls = [call for call in provider.calls if "软上限" not in call["system_prompt"]]
        self.assertEqual(1, len(caution_calls))
        self.assertEqual(1, len(normal_calls))

    def test_at_quote_wake_private_bypass_judge(self):
        provider = FakeProvider()
        plugin, _ = self.make_plugin(provider)
        filt = self.mod.GroupParticipationFilter()
        activity_filter = self.mod.GroupActivityFilter()

        # @ / wake prefix / quoted reply are all flagged is_at_or_wake_command by AstrBot's wake stage.
        for name, event in [
            ("at", FakeEvent(text="在吗", at_or_wake=True)),
            ("wake_prefix", FakeEvent(text="/help", at_or_wake=True)),
            ("quote_reply", FakeEvent(text="回复你", at_or_wake=True)),
            ("private", FakeEvent(umo=FRIEND_UMO, text="你好", private=True)),
        ]:
            with self.subTest(name=name):
                self.assertFalse(filt.filter(event, None), name)
                if name == "private":
                    self.assertFalse(activity_filter.filter(event, None), name)
        # Smart non-@ group message is handled by the plugin gate, not the activity-only tracker.
        normal = FakeEvent(text="普通群消息")
        self.assertTrue(filt.filter(normal, None))
        self.assertFalse(activity_filter.filter(normal, None))
        # Mention-only ordinary messages are activity-tracked then stopped, never judged/replied.
        write_settings(self.root, groups={GROUP_UMO: {"mode": "mention_only"}})
        self.mod.SETTINGS = self.mod._SettingsStore()
        mention_only_normal = FakeEvent(text="仅@模式普通消息")
        self.assertFalse(filt.filter(mention_only_normal, None))
        self.assertTrue(activity_filter.filter(mention_only_normal, None))
        tracked = FakeEvent(text="仅@模式普通消息")
        asyncio.run(plugin.track_group_activity(tracked))
        self.assertTrue(tracked.stopped)
        self.assertFalse(tracked.is_at_or_wake_command)
        self.assertEqual(len(provider.calls), 0)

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

        # Only the group message handlers are decorated; no proactive/scheduled handler exists.
        self.assertEqual(getattr(self.mod.GroupParticipation.smart_group_gate, "_event_message_type", None), "GROUP_MESSAGE")
        self.assertEqual(getattr(self.mod.GroupParticipation.track_group_activity, "_event_message_type", None), "GROUP_MESSAGE")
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

    def test_cold_group_fallback_hint_is_conversational(self):
        provider = FakeProvider(text='{"reply": false, "confidence": 0.99, "reason": "闲聊"}')
        plugin, _ = self.make_plugin(provider)
        event = FakeEvent(text="群里有人吗")
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        self.assertTrue(event.extras["group_participation_decision"]["forced_cold"])

        req = SimpleNamespace(system_prompt="基础提示词")
        asyncio.run(plugin.apply_group_thinking_policy(event, req))
        self.assertIn("中等思考强度", req.system_prompt)
        self.assertIn("不要客服腔", req.system_prompt)
        self.assertIn("不要列清单", req.system_prompt)
        self.assertIn("群聊冷清接话", req.system_prompt)
        self.assertIn("像熟人随口搭话", req.system_prompt)
        self.assertIn("别用固定开场白或客服模板", req.system_prompt)
        # Cold fallback hint is idempotent.
        asyncio.run(plugin.apply_group_thinking_policy(event, req))
        self.assertEqual(1, req.system_prompt.count("群聊冷清接话"))
        # The judge prompt only shapes the decision call and never leaks into the formal reply prompt.
        judge_system = provider.calls[0]["system_prompt"]
        self.assertIn("只输出一个 JSON 对象", judge_system)
        self.assertNotIn("群聊冷清接话", judge_system)
        self.assertNotIn("日常聊天风格", judge_system)
        self.assertNotIn("只输出一个 JSON", req.system_prompt)
        # Non-cold replies do not get the cold hint.
        self.mod.STATE_PATH = self.root / "state_non_cold_hint.json"
        write_settings(self.root)
        self.mod.SETTINGS = self.mod._SettingsStore()
        warm_provider = FakeProvider(text='{"reply": true, "confidence": 0.95, "reason": "ok"}')
        warm_plugin, _ = self.make_plugin(warm_provider)
        self.seed_activity(warm_plugin, 6)
        warm = FakeEvent(text="正常群聊接话")
        asyncio.run(warm_plugin.smart_group_gate(warm))
        warm_req = SimpleNamespace(system_prompt="基础提示词")
        asyncio.run(warm_plugin.apply_group_thinking_policy(warm, warm_req))
        self.assertIn("中等思考强度", warm_req.system_prompt)
        self.assertNotIn("群聊冷清接话", warm_req.system_prompt)

    def test_placeholder_examples_not_images_and_dict_plain_cq_detected(self):
        examples = [
            FakeEvent(text="文档里把[图片]当作占位符，请解释"),
            FakeEvent(text="这段[CQ:image,file=abc.jpg]是日志示例"),
            FakeEvent(text="```\n[图片]\n```"),
            FakeEvent(text="", messages=[SimpleNamespace(type="Plain", text="请解释[图片]这个标记")]),
            FakeEvent(text="", messages=[{"type": "plain", "data": {"text": "请解释[图片]这个标记"}}]),
            FakeEvent(text="", messages=[{"type": "plain", "data": {"text": "日志里出现 [CQ:image,file=abc.jpg] 示例"}}]),
        ]
        for event in examples:
            has_image, _ = self.mod._event_content(event)
            self.assertFalse(has_image, getattr(event, "message_str", "") or event.get_messages())
            text = self.mod._extract_human_text(event)
            self.assertFalse(text.startswith("[图片]"), text)

        real_text = self.mod._extract_human_text(FakeEvent(text="文档里把[图片]当作占位符，请解释"))
        self.assertIn("当作占位符", real_text)

        for event in (
            FakeEvent(text="[CQ:image,file=abc.jpg]"),
            FakeEvent(text="", messages=[{"type": "plain", "data": {"text": "[CQ:image,file=abc.jpg]"}}]),
            FakeEvent(text="", messages=[{"type": "image", "data": {"url": "file:///tmp/a.jpg"}}]),
        ):
            self.assertEqual("[图片]", self.mod._extract_human_text(event))

    def test_image_only_and_image_text_enter_judge_and_keep_original_messages(self):
        provider = FakeProvider(text='{"reply": true, "confidence": 0.95, "reason": "图片相关"}')
        plugin, _ = self.make_plugin(provider)
        self.seed_activity(plugin, 6)
        image = SimpleNamespace(type="Image", url="file:///tmp/photo.jpg")
        event = FakeEvent(text="", messages=[image])
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        self.assertTrue(event.is_at_or_wake_command)
        self.assertTrue(event.is_wake)
        self.assertEqual(1, len(provider.calls))
        self.assertIn("[图片]", provider.calls[0]["prompt"])
        self.assertEqual([image], event.get_messages())

        text_comp = SimpleNamespace(type="Plain", text="帮我看看这张图")
        image2 = SimpleNamespace(type="Image", url="file:///tmp/photo2.jpg")
        event2 = FakeEvent(text="帮我看看这张图", messages=[image2, text_comp])
        asyncio.run(plugin.smart_group_gate(event2))
        self.assertFalse(event2.stopped)
        self.assertTrue(event2.is_at_or_wake_command)
        self.assertEqual(2, len(provider.calls))
        self.assertIn("[图片]", provider.calls[1]["prompt"])
        self.assertIn("帮我看看这张图", provider.calls[1]["prompt"])
        self.assertEqual([image2, text_comp], event2.get_messages())

        # Pure mface/face stays silent and never calls the judge.
        calls_before = len(provider.calls)
        mface_event = FakeEvent(text="", messages=[SimpleNamespace(type="Mface", id=9)])
        asyncio.run(plugin.smart_group_gate(mface_event))
        self.assertTrue(mface_event.stopped)
        self.assertFalse(mface_event.is_at_or_wake_command)
        self.assertEqual(calls_before, len(provider.calls))

        # @ bypass: group filter does not intercept or rewrite image events; normal pipeline keeps the image.
        at_image = SimpleNamespace(type="Image", url="file:///tmp/at.jpg")
        at_event = FakeEvent(text="[图片]", at_or_wake=True, messages=[at_image])
        self.assertFalse(self.mod.GroupParticipationFilter().filter(at_event, None))
        self.assertEqual([at_image], at_event.get_messages())

        # Non-cold image judge decline stays silent; cold image still forces a reply.
        decline_provider = FakeProvider(text='{"reply": false, "confidence": 0.99, "reason": "无意义"}')
        self.mod.STATE_PATH = self.root / "state_image_decline.json"
        decline_plugin, _ = self.make_plugin(decline_provider)
        self.seed_activity(decline_plugin, 6)
        declined = FakeEvent(text="[图片]")
        asyncio.run(decline_plugin.smart_group_gate(declined))
        self.assertTrue(declined.stopped)
        self.mod.STATE_PATH = self.root / "state_cold_image.json"
        cold_plugin, _ = self.make_plugin(decline_provider)
        cold_image = FakeEvent(text="[图片]")
        asyncio.run(cold_plugin.smart_group_gate(cold_image))
        self.assertFalse(cold_image.stopped)
        self.assertTrue(cold_image.is_at_or_wake_command)

        # Image messages respect cooldown per group and stay isolated across groups.
        write_settings(self.root, groups={
            GROUP_UMO: {"mode": "smart", "hourly_limit": 0, "cooldown_seconds": 60},
            GROUP2_UMO: {"mode": "smart", "hourly_limit": 0, "cooldown_seconds": 60},
        })
        self.mod.SETTINGS = self.mod._SettingsStore()
        self.mod.STATE_PATH = self.root / "state_image_cooldown.json"
        cooldown_plugin, _ = self.make_plugin(FakeProvider(text='{"reply": true, "confidence": 0.99, "reason": "ok"}'))
        self.seed_activity(cooldown_plugin, 6)
        first_image = FakeEvent(text="[图片]")
        asyncio.run(cooldown_plugin.smart_group_gate(first_image))
        self.assertFalse(first_image.stopped)
        second_image = FakeEvent(text="[图片]")
        asyncio.run(cooldown_plugin.smart_group_gate(second_image))
        self.assertTrue(second_image.stopped)
        other_group = FakeEvent(umo=GROUP2_UMO, text="[图片]")
        asyncio.run(cooldown_plugin.smart_group_gate(other_group))
        self.assertFalse(other_group.stopped)

    def test_pure_video_enters_judge_and_reply_without_mutating_components(self):
        provider = FakeProvider(text='{"reply": true, "confidence": 0.95, "reason": "视频相关"}')
        plugin, _ = self.make_plugin(provider)
        self.seed_activity(plugin, 6)
        video = SimpleNamespace(type="Video", file="file:///tmp/clip.mp4", url="")
        event = FakeEvent(text="", messages=[video])
        self.assertEqual("[视频]", self.mod._extract_human_text(event))
        self.assertTrue(self.mod.GroupParticipationFilter().filter(event, None))
        asyncio.run(plugin.smart_group_gate(event))
        self.assertFalse(event.stopped)
        self.assertTrue(event.is_at_or_wake_command)
        self.assertTrue(event.is_wake)
        self.assertEqual(1, len(provider.calls))
        self.assertIn("[视频]", provider.calls[0]["prompt"])
        self.assertIn("[视频]", provider.calls[0]["system_prompt"])
        self.assertEqual([video], event.get_messages())
        self.assertEqual("[视频]", self.mod._extract_human_text(FakeEvent(text="[视频]")))
        self.assertEqual("[视频]", self.mod._extract_human_text(FakeEvent(text="", messages=[{"type": "video", "data": {"file": "a.mp4"}}])))

        # Pure video in a cold group still uses cold fallback and preserves components.
        cold_provider = FakeProvider(text='{"reply": false, "confidence": 0.99, "reason": "无意义"}')
        self.mod.STATE_PATH = self.root / "state_video_cold.json"
        cold_plugin, _ = self.make_plugin(cold_provider)
        cold_event = FakeEvent(text="[视频]", messages=[video])
        asyncio.run(cold_plugin.smart_group_gate(cold_event))
        self.assertFalse(cold_event.stopped)
        self.assertTrue(cold_event.is_at_or_wake_command)
        self.assertEqual([video], cold_event.get_messages())

        # Non-cold video judge decline remains silent; @ video bypasses group filter untouched.
        self.mod.STATE_PATH = self.root / "state_video_decline.json"
        decline_provider = FakeProvider(text='{"reply": false, "confidence": 0.99, "reason": "无意义"}')
        decline_plugin, _ = self.make_plugin(decline_provider)
        self.seed_activity(decline_plugin, 6)
        declined = FakeEvent(text="", messages=[video])
        asyncio.run(decline_plugin.smart_group_gate(declined))
        self.assertTrue(declined.stopped)
        at_event = FakeEvent(text="[视频]", at_or_wake=True, messages=[video])
        self.assertFalse(self.mod.GroupParticipationFilter().filter(at_event, None))
        self.assertEqual([video], at_event.get_messages())


if __name__ == "__main__":
    unittest.main(verbosity=2)
