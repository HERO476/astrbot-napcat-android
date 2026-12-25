"""Behavior tests for the bundled account protection plugin."""
import asyncio
import json
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from astrbot_stubs import load_plugin  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_PATH = ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_account_protection/main.py"

FRIEND_UMO = "napcat:FriendMessage:10001"
GROUP_UMO = "napcat:GroupMessage:20001"


class Plain:
    def __init__(self, text):
        self.text = text


class Image:
    pass


class Video:
    pass


class FakeResult:
    def __init__(self, chain, llm=True):
        self.chain = list(chain)
        self._llm = llm

    def is_llm_result(self):
        return self._llm


class FakeEvent:
    def __init__(self, umo=FRIEND_UMO, private=True, result=None, proactive=False, messages=None):
        self.unified_msg_origin = umo
        self._private = private
        self._result = result or FakeResult([Plain("在的")])
        self.stopped = False
        self.cleared = False
        self.is_at_or_wake_command = not proactive
        self.extras = {}
        self._messages = list(messages) if messages is not None else []
        if proactive:
            self.extras["group_participation_decision"] = {"reply": True, "cold": True}
            self.extras["group_participation_reply_plan"] = {"thinking_level": "medium"}

    def get_messages(self):
        return list(self._messages)

    def is_private_chat(self):
        return self._private

    def get_result(self):
        return self._result

    def clear_result(self):
        self.cleared = True
        self._result = None

    def stop_event(self):
        self.stopped = True

    def set_extra(self, key, value):
        self.extras[key] = value

    def get_extra(self, key=None, default=None):
        if key is None:
            return self.extras
        return self.extras.get(key, default)


class FakeContext:
    pass


class AccountProtectionBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.mod = load_plugin(PLUGIN_PATH, "account_protection_under_test")
        self.mod.SETTINGS_PATH = self.root / "account-protection.json"
        self.mod.STATE_PATH = self.root / "account-protection-state.json"
        self.mod.GUARD_PATH = self.root / "account-guard.json"
        self.mod.GROUP_ACTIVITY_PATH = self.root / "group-activity.json"
        self.now = 1_800_000_000.0
        self.write_settings()
        self.write_state(first_used_at=self.now - 30 * 86400)
        self.plugin = self.mod.AccountProtection(FakeContext())
        self.plugin._now = lambda: self.now
        self.sleeps = []
        async def fake_sleep(seconds):
            self.sleeps.append(seconds)
        self.plugin._sleep = fake_sleep

    def tearDown(self):
        self.tmp.cleanup()

    def write_settings(self, mode="custom", **overrides):
        limits = dict(self.mod.CONSERVATIVE_LIMITS)
        limits.update({
            "send_delay_min_seconds": 0,
            "send_delay_max_seconds": 0,
            "session_min_interval_seconds": 0,
        })
        limits.update(overrides)
        self.mod.SETTINGS_PATH.write_text(json.dumps({
            "schema": 1, "mode": mode, "limits": limits,
        }), encoding="utf-8")

    def write_state(self, first_used_at, private=None, groups=None, **extra):
        state = {
            "schema": 1,
            "first_used_at": first_used_at,
            "private": private or {},
            "groups": groups or {},
            "recent_replies": {},
            "last_sent_by_session": {},
            "sent_today": 0,
            "sent_minute": 0,
            "sent_hour": 0,
        }
        state.update(extra)
        self.mod.STATE_PATH.write_text(json.dumps(state), encoding="utf-8")

    def seed_friend(self, umo=FRIEND_UMO, last_at=None):
        self.write_state(
            first_used_at=self.now - 30 * 86400,
            private={umo: {"first_seen_at": self.now - 1000, "last_interaction_at": last_at or self.now - 10}},
        )

    def send(self, event):
        asyncio.run(self.plugin.protect_send(event))
        return event

    def test_default_mode_is_conservative_and_loads_preset_limits(self):
        self.mod.SETTINGS_PATH.unlink()
        settings = self.plugin._load_settings()
        self.assertEqual("conservative", settings["mode"])
        self.assertEqual(2, settings["limits"]["send_delay_min_seconds"])
        self.assertEqual(6, settings["limits"]["send_delay_max_seconds"])
        self.assertEqual(9, settings["limits"]["session_min_interval_seconds"])
        self.assertTrue(settings["limits"]["new_account_mode"])
        self.mod.SETTINGS_PATH.write_text(json.dumps({"schema": 1, "mode": "standard"}), encoding="utf-8")
        standard = self.plugin._load_settings()
        self.assertEqual("standard", standard["mode"])
        self.assertEqual(1, standard["limits"]["send_delay_min_seconds"])
        self.assertFalse(standard["limits"]["new_account_mode"])

    def test_private_recent_friend_is_replied_and_counted(self):
        self.seed_friend()
        event = self.send(FakeEvent(result=FakeResult([Plain("在的")])))
        self.assertFalse(event.stopped)
        self.assertEqual("在的", event.get_result().chain[0].text)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(1, state["sent_today"])
        self.assertEqual(1, state["sent_minute"])
        self.assertEqual(1, state["sent_hour"])
        self.assertEqual(self.now, state["private"][FRIEND_UMO]["last_interaction_at"])

    def test_stranger_first_message_cooldown_then_reply(self):
        self.write_state(first_used_at=self.now - 30 * 86400)
        first = self.send(FakeEvent(result=FakeResult([Plain("你好")])))
        self.assertTrue(first.stopped)
        self.assertTrue(first.cleared)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(self.now, state["private"][FRIEND_UMO]["first_seen_at"])
        self.assertEqual(0, state["sent_today"])

        self.now += 10
        early = self.send(FakeEvent(result=FakeResult([Plain("你好")])))
        self.assertTrue(early.stopped)

        self.now += 111
        later = self.send(FakeEvent(result=FakeResult([Plain("你好")])))
        self.assertFalse(later.stopped)
        self.assertEqual("你好", later.get_result().chain[0].text)

    def test_old_friend_outside_recent_days_enters_cooldown(self):
        self.write_state(first_used_at=self.now - 30 * 86400)
        self.seed_friend(last_at=self.now - 30 * 86400)
        event = self.send(FakeEvent(result=FakeResult([Plain("在吗")])))
        self.assertTrue(event.stopped)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(0, state["private"][FRIEND_UMO]["last_interaction_at"])

    def test_global_minute_hour_day_limits(self):
        self.seed_friend()
        self.write_settings(day_limit=1, hour_limit=10, minute_limit=10)
        first = self.send(FakeEvent(result=FakeResult([Plain("第一条")])))
        self.assertFalse(first.stopped)
        second = self.send(FakeEvent(result=FakeResult([Plain("第二条")])))
        self.assertTrue(second.stopped)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(1, state["sent_today"])

        self.write_settings(day_limit=100, minute_limit=1, hour_limit=100)
        self.write_state(
            first_used_at=self.now - 30 * 86400,
            private={FRIEND_UMO: {"first_seen_at": self.now - 1000, "last_interaction_at": self.now - 10}},
        )
        third = self.send(FakeEvent(result=FakeResult([Plain("第三条")])))
        self.assertFalse(third.stopped)
        fourth = self.send(FakeEvent(result=FakeResult([Plain("第四条")])))
        self.assertTrue(fourth.stopped)

    def test_group_proactive_limits_are_per_group_and_mention_bypasses(self):
        self.write_settings(group_hour_limit=1, group_day_limit=10)
        self.write_state(first_used_at=self.now - 30 * 86400)
        first = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("接一句")])))
        self.assertFalse(first.stopped)
        second = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("再接一句")])))
        self.assertTrue(second.stopped)
        mention = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=False, result=FakeResult([Plain("@回复")])))
        self.assertFalse(mention.stopped)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(1, state["groups"][GROUP_UMO]["sent_hour"])

    def test_two_consecutive_silent_proactive_groups_pause_until_expiry(self):
        self.write_settings(
            group_hour_limit=0,
            group_day_limit=0,
            no_reply_window_seconds=60,
            proactive_stop_after=2,
            proactive_pause_seconds=3600,
        )
        self.write_state(first_used_at=self.now - 30 * 86400)
        self.mod.GROUP_ACTIVITY_PATH.write_text("{}", encoding="utf-8")
        first = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("第一次")])))
        self.assertFalse(first.stopped)
        self.now += 120
        second = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("第二次")])))
        self.assertFalse(second.stopped)
        self.now += 120
        third = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("第三次")])))
        self.assertTrue(third.stopped)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertGreater(state["groups"][GROUP_UMO]["proactive_paused_until"], self.now)
        # Pause expires after 3600s; proactive can resume.
        self.now += 3601
        fourth = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("恢复")])))
        self.assertFalse(fourth.stopped)

    def test_followup_activity_resets_no_reply_streak(self):
        self.write_settings(
            group_hour_limit=0,
            group_day_limit=0,
            no_reply_window_seconds=60,
            proactive_stop_after=2,
        )
        self.write_state(first_used_at=self.now - 30 * 86400)
        self.mod.GROUP_ACTIVITY_PATH.write_text(json.dumps({GROUP_UMO: [self.now + 20]}), encoding="utf-8")
        first = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("第一次")])))
        self.assertFalse(first.stopped)
        self.now += 50
        second = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("第二次")])))
        self.assertFalse(second.stopped)
        state = json.loads(self.mod.STATE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(0, state["groups"][GROUP_UMO]["no_reply_streak"])

    def test_quiet_hours_only_suppress_group_proactive(self):
        self.write_settings(quiet_start_hour=23, quiet_end_hour=7)
        self.seed_friend()
        quiet_ts = time.mktime((2026, 12, 25, 23, 30, 0, 0, 0, -1))
        self.now = quiet_ts
        self.plugin._now = lambda: self.now
        proactive = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=True, result=FakeResult([Plain("主动")])))
        self.assertTrue(proactive.stopped)
        mention = self.send(FakeEvent(umo=GROUP_UMO, private=False, proactive=False, result=FakeResult([Plain("@回复")])))
        self.assertFalse(mention.stopped)
        private = self.send(FakeEvent(umo=FRIEND_UMO, private=True, result=FakeResult([Plain("私聊回复")])))
        self.assertFalse(private.stopped)

    def test_content_filter_links_qr_phone_length_media_and_duplicates(self):
        self.seed_friend()
        self.write_settings(max_reply_chars=80)
        event = self.send(FakeEvent(result=FakeResult([
            Plain("看这里 https://evil.example 二维码 扫码 13800138000 正常内容"),
            Image(),
        ])))
        self.assertFalse(event.stopped)
        chain = event.get_result().chain
        self.assertEqual(1, len(chain))
        text = chain[0].text
        self.assertIn("正常内容", text)
        self.assertNotIn("http", text)
        self.assertNotIn("13800138000", text)
        self.assertNotIn("二维码", text)
        self.assertNotIn("扫码", text)
        self.assertLessEqual(len(text), 80)

        duplicate = self.send(FakeEvent(result=FakeResult([Plain(text)])))
        self.assertTrue(duplicate.stopped)

        self.write_settings(max_reply_chars=20)
        self.seed_friend()
        long_reply = self.send(FakeEvent(result=FakeResult([Plain("这是一段很长很长的回复内容" * 10)])))
        self.assertFalse(long_reply.stopped)
        self.assertLessEqual(len(long_reply.get_result().chain[0].text), 20)

        self.seed_friend()
        media_only = self.send(FakeEvent(result=FakeResult([Image()])))
        self.assertTrue(media_only.stopped)

    def test_account_guard_blocks_until_cooldown_then_allows(self):
        self.seed_friend()
        self.mod.GUARD_PATH.write_text(json.dumps({
            "schema": 1, "status": "abnormal", "reason": "LOGGED_OUT",
            "cooldown_until_ms": int((self.now + 600) * 1000),
        }), encoding="utf-8")
        blocked = self.send(FakeEvent(result=FakeResult([Plain("在的")])))
        self.assertTrue(blocked.stopped)
        self.now += 601
        allowed = self.send(FakeEvent(result=FakeResult([Plain("在的")])))
        self.assertFalse(allowed.stopped)

    def test_new_account_factor_halves_limits_for_first_three_days(self):
        self.write_settings(day_limit=10, hour_limit=10, minute_limit=10, new_account_mode=True)
        self.write_state(first_used_at=self.now, private={
            FRIEND_UMO: {"first_seen_at": self.now - 1000, "last_interaction_at": self.now - 10},
        })
        state = self.plugin._load_state(self.now)
        factor = self.mod.new_account_factor(state["first_used_at"], self.now, True)
        self.assertEqual(0.5, factor)
        prepared = self.plugin._prepare_send(
            {"umo": FRIEND_UMO, "is_private": True, "is_group": False, "is_group_proactive": False},
            [{"kind": "plain", "text": "第一条"}],
            self.now,
        )
        self.assertTrue(prepared["allowed"])
        self.assertEqual(5, prepared["state"]["today_limit"])
        self.assertEqual(1, prepared["state"]["new_account_day"])
        after_three_days = self.now + 3 * 86400
        self.assertEqual(0.75, self.mod.new_account_factor(state["first_used_at"], after_three_days, True))
        after_seven_days = self.now + 7 * 86400
        self.assertEqual(1.0, self.mod.new_account_factor(state["first_used_at"], after_seven_days, True))

    def test_delay_and_session_min_interval_are_computed(self):
        self.seed_friend()
        self.write_settings(
            send_delay_min_seconds=2,
            send_delay_max_seconds=2,
            session_min_interval_seconds=9,
        )
        original_uniform = self.mod.random.uniform
        self.mod.random.uniform = lambda a, b: float(a)
        try:
            first = self.plugin._prepare_send(
                {"umo": FRIEND_UMO, "is_private": True, "is_group": False, "is_group_proactive": False},
                [{"kind": "plain", "text": "第一条"}],
                self.now,
            )
            self.assertTrue(first["allowed"])
            self.assertEqual(2.0, first["delay"])
            self.plugin._write_state(first["state"])
            self.now += 2.5
            second = self.plugin._prepare_send(
                {"umo": FRIEND_UMO, "is_private": True, "is_group": False, "is_group_proactive": False},
                [{"kind": "plain", "text": "第二条"}],
                self.now,
            )
            self.assertTrue(second["allowed"])
            self.assertAlmostEqual(8.5, second["delay"], places=2)
        finally:
            self.mod.random.uniform = original_uniform

    def test_plugin_errors_fail_open_and_never_block_message(self):
        self.seed_friend()
        original = self.plugin._prepare_send
        self.plugin._prepare_send = lambda *a, **k: (_ for _ in ()).throw(RuntimeError("boom"))
        event = FakeEvent(result=FakeResult([Plain("原文")]))
        asyncio.run(self.plugin.protect_send(event))
        self.assertFalse(event.stopped)
        self.assertEqual("原文", event.get_result().chain[0].text)
        self.plugin._prepare_send = original

    def test_non_llm_result_is_untouched(self):
        self.seed_friend()
        event = self.send(FakeEvent(result=FakeResult([Plain("系统消息")], llm=False)))
        self.assertFalse(event.stopped)
        self.assertEqual("系统消息", event.get_result().chain[0].text)

    def test_inbound_video_component_is_never_removed_by_outbound_filter(self):
        self.seed_friend()
        video = Video()
        plain = Plain("看看这个视频")
        event = self.send(FakeEvent(
            result=FakeResult([Plain("看过了"), Image()]),
            messages=[video, plain],
        ))
        self.assertFalse(event.stopped)
        self.assertEqual([video, plain], event.get_messages())
        self.assertIs(video, event.get_messages()[0])
        # Outbound media is still filtered from the LLM result only.
        self.assertEqual(1, len(event.get_result().chain))
        self.assertEqual("看过了", event.get_result().chain[0].text)


if __name__ == "__main__":
    unittest.main(verbosity=2)
