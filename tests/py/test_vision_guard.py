"""Behavior tests for the bundled vision capability guard plugin."""
import asyncio
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent))
from astrbot_stubs import load_plugin  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_PATH = ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_vision_guard/main.py"


class FakeEvent:
    def __init__(self, text="", messages=None, umo="napcat:GroupMessage:20001"):
        self.message_str = text
        self._messages = messages
        self.unified_msg_origin = umo
        self.extras = {}

    def get_messages(self):
        return list(self._messages or [])

    def set_extra(self, key, value):
        self.extras[key] = value


class FakeRequest:
    def __init__(self, system_prompt="基础提示词"):
        self.system_prompt = system_prompt


class FakeContext:
    def __init__(self, provider=None, config=None):
        self.provider = provider
        self.config = config or {}

    async def get_using_provider_async(self, umo=None):
        return self.provider

    def get_config(self):
        return self.config


class VisionGuardBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.mod = load_plugin(PLUGIN_PATH, "vision_guard_under_test")
        self.plugin = self.mod.VisionGuard(FakeContext())

    def test_vision_provider_keeps_image_and_adds_no_unsupported_prompt(self):
        image = SimpleNamespace(type="Image", url="file:///tmp/a.jpg")
        event = FakeEvent(messages=[image])
        provider = SimpleNamespace(provider_config={"modalities": ["text", "image", "tool_use"]})
        plugin = self.mod.VisionGuard(FakeContext(provider=provider))
        req = FakeRequest("基础提示词")
        asyncio.run(plugin.ensure_vision_capability(event, req))
        self.assertEqual("基础提示词", req.system_prompt)
        self.assertTrue(event.extras.get("vision_image_understood"))
        self.assertNotIn("vision_unsupported", event.extras)
        self.assertEqual([image], event.get_messages())

    def test_unsupported_text_only_model_gets_explicit_chinese_notice(self):
        image = SimpleNamespace(type="Image", url="file:///tmp/a.jpg")
        event = FakeEvent(messages=[image])
        provider = SimpleNamespace(provider_config={"modalities": ["text", "tool_use"]})
        plugin = self.mod.VisionGuard(FakeContext(provider=provider))
        req = FakeRequest("基础人格")
        asyncio.run(plugin.ensure_vision_capability(event, req))
        self.assertTrue(event.extras.get("vision_unsupported"))
        self.assertIn("当前模型不支持图片", req.system_prompt)
        self.assertIn("基础人格", req.system_prompt)
        self.assertIn(self.mod.UNSUPPORTED_MARKER, req.system_prompt)
        # Idempotent and never drops the original image component.
        asyncio.run(plugin.ensure_vision_capability(event, req))
        self.assertEqual(1, req.system_prompt.count(self.mod.UNSUPPORTED_MARKER))
        self.assertEqual([image], event.get_messages())

    def test_missing_none_empty_modalities_are_undeclared_and_not_misprompted(self):
        for provider_config in (
            {"model": "some-model"},
            {"model": "some-model", "modalities": None},
            {"model": "some-model", "modalities": []},
            {"model": "some-model", "modalities": ""},
        ):
            event = FakeEvent(text="[图片]")
            provider = SimpleNamespace(id="preset-model", provider_config=provider_config)
            plugin = self.mod.VisionGuard(FakeContext(provider=provider))
            req = FakeRequest("基础")
            asyncio.run(plugin.ensure_vision_capability(event, req))
            self.assertEqual("基础", req.system_prompt, provider_config)
            self.assertNotIn("vision_unsupported", event.extras)
            self.assertTrue(event.extras.get("vision_undeclared"), provider_config)

    def test_explicit_text_only_modalities_prompt_unsupported(self):
        event = FakeEvent(text="[图片]")
        provider = SimpleNamespace(id="preset-model", provider_config={
            "model": "some-model", "modalities": ["text", "tool_use"],
        })
        plugin = self.mod.VisionGuard(FakeContext(provider=provider))
        req = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(event, req))
        self.assertIn("当前模型不支持图片", req.system_prompt)
        self.assertTrue(event.extras.get("vision_unsupported"))
        self.assertNotIn("vision_undeclared", event.extras)

    def test_config_provider_entry_modalities_are_used(self):
        provider = SimpleNamespace(id="model-a", provider_config={})
        config = {
            "provider": [
                {"id": "model-a", "model": "vision-a", "enable": True, "modalities": ["text", "image", "tool_use"]},
            ]
        }
        plugin = self.mod.VisionGuard(FakeContext(provider=provider, config=config))
        event = FakeEvent(text="[图片]")
        req = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(event, req))
        self.assertEqual("基础", req.system_prompt)
        self.assertTrue(event.extras.get("vision_image_understood"))

        disabled = {
            "provider": [
                {"id": "model-a", "model": "text-a", "enable": True, "modalities": ["text", "tool_use"]},
            ]
        }
        plugin2 = self.mod.VisionGuard(FakeContext(provider=provider, config=disabled))
        event2 = FakeEvent(text="[图片]")
        req2 = FakeRequest("基础")
        asyncio.run(plugin2.ensure_vision_capability(event2, req2))
        self.assertIn("当前模型不支持图片", req2.system_prompt)

    def test_text_and_mface_events_are_untouched(self):
        image_provider = SimpleNamespace(provider_config={"modalities": ["text", "tool_use"]})
        plugin = self.mod.VisionGuard(FakeContext(provider=image_provider))
        for event in (
            FakeEvent(text="今天天气不错"),
            FakeEvent(text="", messages=[SimpleNamespace(type="Plain", text="在吗")]),
            FakeEvent(text="", messages=[SimpleNamespace(type="Mface", id=12)]),
            FakeEvent(text="[表情:12]"),
        ):
            req = FakeRequest("基础")
            asyncio.run(plugin.ensure_vision_capability(event, req))
            self.assertEqual("基础", req.system_prompt)
            self.assertNotIn("vision_unsupported", event.extras)

        # Raw fallback is strict whole-message only: exact CQ code is detected, embedded examples are not.
        raw_exact = FakeEvent(text="[CQ:image,file=abc.jpg]")
        req = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(raw_exact, req))
        self.assertIn("当前模型不支持图片", req.system_prompt)
        raw_placeholder_exact = FakeEvent(text="[图片]")
        req = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(raw_placeholder_exact, req))
        self.assertIn("当前模型不支持图片", req.system_prompt)

    def test_placeholder_examples_codes_and_dict_plain_are_classified_strictly(self):
        provider = SimpleNamespace(id="text-model", provider_config={
            "model": "text", "modalities": ["text", "tool_use"],
        })
        plugin = self.mod.VisionGuard(FakeContext(provider=provider))
        # Negative examples: placeholder mentioned in docs, code, logs or plain explanation text.
        negatives = [
            FakeEvent(text="文档里把[图片]当作占位符，请解释"),
            FakeEvent(text="```\n[图片]\n```"),
            FakeEvent(text="这段[CQ:image,file=abc.jpg]是日志示例"),
            FakeEvent(messages=[SimpleNamespace(type="Plain", text="请解释[图片]这个标记")]),
            FakeEvent(messages=[{"type": "plain", "data": {"text": "请解释[图片]这个标记"}}]),
            FakeEvent(messages=[{"type": "plain", "data": {"text": "日志里出现 [CQ:image,file=abc.jpg] 示例"}}]),
            FakeEvent(text=""),
        ]
        for event in negatives:
            req = FakeRequest("基础")
            asyncio.run(plugin.ensure_vision_capability(event, req))
            self.assertEqual("基础", req.system_prompt, getattr(event, "message_str", "") or event.get_messages())
            self.assertNotIn("vision_unsupported", event.extras)

        # Positive: exact raw CQ token carried by dict Plain (not missed), and real dict Image component.
        dict_plain_cq = FakeEvent(messages=[{"type": "plain", "data": {"text": "[CQ:image,file=abc.jpg]"}}])
        req = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(dict_plain_cq, req))
        self.assertIn("当前模型不支持图片", req.system_prompt)

        dict_image = FakeEvent(messages=[{"type": "image", "data": {"url": "file:///tmp/a.jpg"}}])
        req2 = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(dict_image, req2))
        self.assertIn("当前模型不支持图片", req2.system_prompt)

        # Dict Plain with a real Image component still wins as real image regardless of text.
        mixed = FakeEvent(messages=[
            SimpleNamespace(type="Plain", text="请解释[图片]这个标记"),
            {"type": "image", "data": {"url": "file:///tmp/b.jpg"}},
        ])
        req3 = FakeRequest("基础")
        asyncio.run(plugin.ensure_vision_capability(mixed, req3))
        self.assertIn("当前模型不支持图片", req3.system_prompt)


if __name__ == "__main__":
    unittest.main(verbosity=2)
