"""Behavior tests for the bundled natural-chat style plugin."""
import asyncio
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from astrbot_stubs import load_plugin  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_PATH = ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_chat_style/main.py"
PERSONAS_PATH = ROOT / "app/src/main/assets/runtime/presets/personas/plugin/personas.json"


class Plain:
    def __init__(self, text):
        self.text = text


class Image:
    def __init__(self, url="https://example.com/a.png"):
        self.url = url


class FakeResult:
    def __init__(self, chain, llm=True):
        self.chain = chain
        self._llm = llm

    def is_llm_result(self):
        return self._llm


class FakeEvent:
    def __init__(self, private=True, umo=None, text="在吗"):
        self._private = private
        self.unified_msg_origin = umo or (
            "napcat:FriendMessage:10001" if private else "napcat:GroupMessage:20001"
        )
        self.message_str = text
        self.result = None
        self.extras = {}

    def is_private_chat(self):
        return self._private

    def get_result(self):
        return self.result

    def set_extra(self, key, value):
        self.extras[key] = value

    def get_extra(self, key=None, default=None):
        if key is None:
            return self.extras
        return self.extras.get(key, default)


class FakeRequest:
    def __init__(self, system_prompt="基础人格提示词\n# 边界\n不涉黄"):
        self.system_prompt = system_prompt


class ChatStyleBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.mod = load_plugin(PLUGIN_PATH, "chat_style_under_test")
        self.plugin = self.mod.ChatStyle(context=object())

    def test_prompt_composition_private_vs_group(self):
        private_prompt = self.mod.build_chat_style_prompt(is_group=False)
        group_prompt = self.mod.build_chat_style_prompt(is_group=True)
        self.assertIn(self.mod.CHAT_STYLE_MARKER, private_prompt)
        self.assertIn(self.mod.CHAT_STYLE_MARKER, group_prompt)
        # Common rules: short natural chat, banned scripted connectors/boilerplate, no markdown/emoji/question spam.
        self.assertIn("保持原有人格的性格、称呼和边界", private_prompt)
        self.assertIn("像熟人日常聊天", private_prompt)
        self.assertIn("不要每次都总结", private_prompt)
        self.assertIn("优先级是先完成对方当前任务和格式要求", private_prompt)
        self.assertIn("承接当前对话里已经确认的信息", private_prompt)
        self.assertIn("不写“首先、其次、最后、总之、综上所述”", private_prompt)
        self.assertIn("希望这些对你有帮助", private_prompt)
        self.assertIn("作为一个 AI", private_prompt)
        self.assertIn("Markdown 标题、编号列表、项目符号", private_prompt)
        self.assertIn("不堆 emoji", private_prompt)
        self.assertIn("自然不等于冒犯", private_prompt)
        self.assertIn("不篡改事实", private_prompt)
        # Length policy: private 1-3 sentences, group shorter 1-2 sentences.
        self.assertIn("默认回 1 到 3 句", private_prompt)
        self.assertIn("对方认真提问或明确需要说明时再展开", private_prompt)
        self.assertNotIn("比私聊更短", private_prompt)
        self.assertIn("比私聊更短", group_prompt)
        self.assertIn("默认 1 到 2 句", group_prompt)
        self.assertIn("像在群里顺口接一句", group_prompt)
        self.assertEqual(self.mod.CHAT_STYLE_PRIVATE_PROMPT, self.mod.reply_length_hint(False))
        self.assertEqual(self.mod.CHAT_STYLE_GROUP_PROMPT, self.mod.reply_length_hint(True))

        # Hook appends the style layer once, preserving the original persona and boundaries.
        req = FakeRequest("原人格提示词\n不涉黄")
        asyncio.run(self.plugin.inject_chat_style(FakeEvent(private=True), req))
        self.assertTrue(req.system_prompt.startswith("原人格提示词"))
        self.assertIn("不涉黄", req.system_prompt)
        self.assertIn("默认回 1 到 3 句", req.system_prompt)
        self.assertNotIn("比私聊更短", req.system_prompt)
        asyncio.run(self.plugin.inject_chat_style(FakeEvent(private=True), req))
        self.assertEqual(1, req.system_prompt.count(self.mod.CHAT_STYLE_MARKER))

        group_req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(FakeEvent(private=False), group_req))
        self.assertIn("比私聊更短", group_req.system_prompt)
        self.assertIn("默认 1 到 2 句", group_req.system_prompt)

        # Event without is_private_chat falls back to UMO detection.
        class UmoOnlyEvent:
            unified_msg_origin = "napcat:GroupMessage:30001"

        req2 = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(UmoOnlyEvent(), req2))
        self.assertIn("比私聊更短", req2.system_prompt)

        # Explicit step/list requests are recorded for decorating and hinted in the prompt.
        step_event = FakeEvent(text="帮我把步骤列一下")
        step_req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(step_event, step_req))
        self.assertTrue(step_event.extras["chat_style_preserve_lists"])
        self.assertIn("当前用户明确要步骤/清单", step_req.system_prompt)
        normal_event = FakeEvent(text="今天好累")
        normal_req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(normal_event, normal_req))
        self.assertFalse(normal_event.extras["chat_style_preserve_lists"])
        self.assertNotIn("当前用户明确要步骤/清单", normal_req.system_prompt)

    def test_dialogue_mode_hints_keep_persona_useful(self):
        cases = (
            ("在吗", "greeting", "直接自然地接住即可"),
            ("今天好累，什么都不想做", "emotion", "先回应对方的感受"),
            ("帮我检查一下这个设置为什么失败？", "task", "先交付能直接使用的答案"),
            ("我现在呼吸困难，救命", "urgent", "收起玩笑和角色化表达"),
            ("谢谢你，晚安", "thanks_goodbye", "尊重对方结束对话"),
            ("楼下刚下雨了", "casual", "当前是普通闲聊"),
        )
        for text, expected, hint in cases:
            with self.subTest(text=text):
                self.assertEqual(expected, self.mod.classify_dialogue_mode(text))
                event = FakeEvent(text=text)
                req = FakeRequest("基础人格提示词")
                asyncio.run(self.plugin.inject_chat_style(event, req))
                self.assertEqual(expected, event.extras["chat_style_dialogue_mode"])
                self.assertIn(hint, req.system_prompt)

        # The mode is event-local and is still recorded when another hook already added the marker.
        event = FakeEvent(text="怎么设置？")
        req = FakeRequest("已有提示词\n" + self.mod.CHAT_STYLE_MARKER)
        asyncio.run(self.plugin.inject_chat_style(event, req))
        self.assertEqual("task", event.extras["chat_style_dialogue_mode"])
        self.assertEqual(1, req.system_prompt.count(self.mod.CHAT_STYLE_MARKER))

    def test_code_and_table_requests_keep_original_formatting(self):
        for text in (
            "请给我一段 Python 代码，保留格式",
            "把结果整理成 JSON，不要改格式",
            "用 Markdown 表格比较这两个方案",
        ):
            with self.subTest(text=text):
                event = FakeEvent(text=text)
                req = FakeRequest("基础提示词")
                asyncio.run(self.plugin.inject_chat_style(event, req))
                self.assertTrue(event.extras["chat_style_preserve_formatting"])
                self.assertIn("保持语法、字段名和原有换行", req.system_prompt)

        event = FakeEvent(text="请给我 Markdown 表格和代码，保留格式")
        req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(event, req))
        original = (
            "# 结果\n"
            "| 名称 | 值 |\n"
            "| --- | --- |\n"
            "| a | `1` |\n"
            "```python\n"
            "print('hi')\n"
            "```\n"
            "希望这些对你有帮助！"
        )
        plain = Plain(original)
        event.result = FakeResult([plain], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        self.assertIn("# 结果", plain.text)
        self.assertIn("| 名称 | 值 |", plain.text)
        self.assertIn("| a | `1` |", plain.text)
        self.assertIn("```python", plain.text)
        self.assertIn("print('hi')", plain.text)
        self.assertNotIn("希望这些对你有帮助", plain.text)

    def test_postprocess_removes_markdown_and_lists_keeps_facts(self):
        text = (
            "# 周末安排\n"
            "先说结论：**周六上午 10:00** 去体检，地址 https://example.com/a?x=1&y=2 。\n"
            "- 带身份证\n"
            "- 空腹 8 小时\n"
            "1. 先取号\n"
            "2. 再抽血\n"
            "> 注意事项：别迟到。"
        )
        cleaned = self.mod.clean_reply_text(text)
        for marker in ("# 周末安排", "**", "\n- ", "\n1. ", "\n2. ", "> "):
            self.assertNotIn(marker, cleaned)
        for fact in (
            "周末安排", "周六上午 10:00", "https://example.com/a?x=1&y=2",
            "带身份证", "空腹 8 小时", "先取号", "再抽血", "注意事项：别迟到",
        ):
            self.assertIn(fact, cleaned)
        self.assertNotIn("；；", cleaned)

        # Fenced code blocks are kept intact (no fact/code corruption).
        code_text = (
            "可以这样看：\n"
            "```python\n"
            "# keep comment\n"
            "print('hi')\n"
            "```\n"
            "运行后输出 hi。"
        )
        code_cleaned = self.mod.clean_reply_text(code_text)
        self.assertIn("```python", code_cleaned)
        self.assertIn("# keep comment", code_cleaned)
        self.assertIn("print('hi')", code_cleaned)
        self.assertIn("运行后输出 hi。", code_cleaned)

        # Decorating hook mutates only LLM Plain text; non-LLM results and non-text components stay.
        plain = Plain("**重点**：明天 9 点开会。\n- 带电脑\n希望这些对你有帮助！")
        image = Image()
        event = FakeEvent()
        event.result = FakeResult([plain, image], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        self.assertNotIn("**", plain.text)
        self.assertNotIn("希望这些对你有帮助", plain.text)
        self.assertIn("重点：明天 9 点开会。", plain.text)
        self.assertIn("带电脑", plain.text)
        self.assertEqual("https://example.com/a.png", image.url)

        untouched = Plain("# 非 LLM 消息\n- 原样保留")
        other = FakeEvent()
        other.result = FakeResult([untouched], llm=False)
        asyncio.run(self.plugin.polish_reply(other))
        self.assertEqual("# 非 LLM 消息\n- 原样保留", untouched.text)

    def test_length_policy_short_vs_serious_question(self):
        private_prompt = self.mod.build_chat_style_prompt(is_group=False)
        self.assertIn("对方问得短就短回", private_prompt)
        self.assertIn("不要每次都总结、说教、给建议或追问", private_prompt)
        self.assertIn("默认回 1 到 3 句", private_prompt)
        group_prompt = self.mod.build_chat_style_prompt(is_group=True)
        self.assertIn("比私聊更短", group_prompt)
        self.assertIn("默认 1 到 2 句", group_prompt)

        # Post-processing is cleanup only: it never truncates a long serious answer or drops key facts.
        long_text = "背景先说清楚：" + ("这是过程说明。" * 60) + "结论是 2027 年 3 月 5 日截止，金额 123456 元。"
        cleaned = self.mod.clean_reply_text(long_text)
        self.assertEqual(len(long_text), len(cleaned))
        self.assertIn("2027 年 3 月 5 日截止", cleaned)
        self.assertIn("123456 元", cleaned)
        self.assertFalse(cleaned.endswith("？"))
        self.assertEqual(long_text, self.mod.clean_reply_text(cleaned))

    def test_boilerplate_phrases_removed_and_persona_boundaries_kept(self):
        text = (
            "首先，你可以先备份数据。其次，重启设备。总之，希望这些对你有帮助！"
            "作为一个 AI，我只是提供参考。如果还有其他问题，随时告诉我。"
        )
        cleaned = self.mod.clean_reply_text(text)
        for banned in (
            "首先", "其次", "总之", "希望这些对你有帮助", "作为一个 AI",
            "如果还有其他问题", "随时告诉我",
        ):
            self.assertNotIn(banned, cleaned)
        for fact in ("备份数据", "重启设备"):
            self.assertIn(fact, cleaned)
        self.assertEqual("你可以先备份数据。重启设备。", cleaned)
        # Only pure service sentences are removed; a pure service reply becomes empty
        # (the plugin keeps original text instead of sending an empty message).
        self.assertEqual("", self.mod.clean_reply_text("希望这些对你有帮助！"))

        # Check what is actually sent to the model. Shared style is appended
        # by the plugin, while persona-specific instructions stay in the preset.
        doc = json.loads(PERSONAS_PATH.read_text(encoding="utf-8"))
        by_id = {item["persona_id"]: item["system_prompt"] for item in doc["personas"]}
        self.assertEqual(22, len(doc["personas"]))
        self.assertEqual(22, len(by_id))
        for persona_id, prompt in by_id.items():
            self.assertIn("# 边界（必须遵守）", prompt, persona_id)
            self.assertIn("不涉黄", prompt, persona_id)
            for private in (True, False):
                with self.subTest(persona=persona_id, private=private):
                    req = FakeRequest(prompt)
                    event = FakeEvent(private=private)
                    asyncio.run(self.plugin.inject_chat_style(event, req))
                    self.assertTrue(req.system_prompt.startswith(prompt.rstrip()))
                    self.assertEqual(1, req.system_prompt.count(self.mod.CHAT_STYLE_MARKER))
                    style = req.system_prompt.partition(self.mod.CHAT_STYLE_MARKER)[2]
                    self.assertIn("像熟人日常聊天", style)
                    self.assertRegex(style, r"不写[^。\n]*首先[^。\n]*其次[^。\n]*总之")
                    self.assertIn(self.mod.reply_length_hint(not private), style)
        # The old template-heavy lines were actually replaced, not just appended to.
        self.assertNotIn("先给结论，再给 2-3 条理由", by_id["知性专业"])
        self.assertNotIn("回答尽量给顺序或清单", by_id["执事"])
        self.assertNotIn("先站队共情，再吐槽事情，最后给一句实在建议", by_id["毒舌闺蜜"])
        # Style prompt preserves persona boundary instructions rather than overriding persona.
        self.assertIn("保持原有人格的性格、称呼和边界", self.mod.CHAT_STYLE_COMMON_PROMPT)

    def test_cold_group_fallback_still_replies_with_human_hint(self):
        group_plugin = (ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_group_participation/main.py").read_text(encoding="utf-8")
        self.assertIn("COLD_FALLBACK_PROMPT", group_plugin)
        self.assertIn("群聊冷清接话", group_plugin)
        self.assertIn("像熟人随口搭话", group_plugin)
        self.assertIn("别用固定开场白或客服模板", group_plugin)
        self.assertIn("冷清群", group_plugin)
        self.assertIn("cold_group_fallback", group_plugin)
        # Formal thinking prompts ask to think internally, not to write formal checklist answers.
        self.assertIn("不要客服腔", group_plugin)
        self.assertIn("不要列清单", group_plugin)
        self.assertIn("保持谨慎", group_plugin)
        self.assertNotIn("给出具体、有依据、有分寸的回答", group_plugin)
        self.assertNotIn("谨慎、具体且有帮助的回答", group_plugin)
        # Judge prompt stays isolated and still requires pure JSON.
        self.assertIn("只输出一个 JSON 对象", group_plugin)
        self.assertNotIn("【日常聊天风格】", group_plugin)

    def test_explicit_step_request_preserves_numbering_and_newlines(self):
        for text in (
            "请把操作步骤列一下", "给我一个清单", "帮我分步骤说明", "把步骤列出来",
            "我想看看具体步骤", "步骤是什么", "有哪些步骤", "具体步骤有哪些",
            "详细步骤", "告诉我具体步骤",
        ):
            self.assertTrue(self.mod.wants_steps_or_list(FakeEvent(text=text)), text)
        for text in ("今天好累啊", "在吗", "我有点困", "今天天气不错", "这个步骤有问题"):
            self.assertFalse(self.mod.wants_steps_or_list(FakeEvent(text=text)), text)

        event = FakeEvent(text="步骤是什么")
        req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(event, req))
        self.assertTrue(event.extras["chat_style_preserve_lists"])
        self.assertIn("当前用户明确要步骤/清单", req.system_prompt)

        multiline = Plain("步骤：\n1. 打开设置\n2. 点击更新\n3. 重启应用\n希望这些对你有帮助！")
        event.result = FakeResult([multiline], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        lines = [line.strip() for line in multiline.text.splitlines() if line.strip()]
        self.assertEqual("步骤：", lines[0])
        self.assertIn("1. 打开设置", lines)
        self.assertIn("2. 点击更新", lines)
        self.assertIn("3. 重启应用", lines)
        self.assertNotIn("希望这些对你有帮助", multiline.text)
        self.assertNotIn("打开设置；点击更新", multiline.text)

        # All newly covered question forms also keep model numbered lists unflattened.
        for ask in ("我想看看具体步骤", "有哪些步骤", "具体步骤有哪些"):
            ask_event = FakeEvent(text=ask)
            ask_req = FakeRequest("基础提示词")
            asyncio.run(self.plugin.inject_chat_style(ask_event, ask_req))
            self.assertTrue(ask_event.extras["chat_style_preserve_lists"], ask)
            ask_plain = Plain("步骤：\n1. 打开设置\n2. 点击更新")
            ask_event.result = FakeResult([ask_plain], llm=True)
            asyncio.run(self.plugin.polish_reply(ask_event))
            self.assertIn("1. 打开设置", ask_plain.text, ask)
            self.assertIn("2. 点击更新", ask_plain.text, ask)

        # Inline numbered steps from the report become proper numbered lines, not flattened.
        inline = "步骤：1. 打开设置 2. 点击更新 3. 重启应用"
        cleaned = self.mod.clean_reply_text(inline, preserve_lists=True)
        lines = [line.strip() for line in cleaned.splitlines() if line.strip()]
        self.assertEqual(["步骤：", "1. 打开设置", "2. 点击更新", "3. 重启应用"], lines)

        # Bullet lists also keep markers and newlines when explicitly requested.
        bullets = self.mod.clean_reply_text("清单：\n- 打开设置\n- 点击更新", preserve_lists=True)
        self.assertIn("- 打开设置", bullets)
        self.assertIn("- 点击更新", bullets)
        self.assertEqual(3, len([line for line in bullets.splitlines() if line.strip()]))

    def test_ordinary_chat_still_flattens_lists_and_keeps_code_facts(self):
        event = FakeEvent(text="今天好累啊")
        req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(event, req))
        self.assertFalse(event.extras["chat_style_preserve_lists"])
        plain = Plain("步骤：\n1. 打开设置\n2. 点击更新\n3. 重启应用")
        event.result = FakeResult([plain], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        self.assertNotIn("1. 打开设置", plain.text)
        self.assertIn("打开设置；点击更新；重启应用", plain.text)
        self.assertEqual(
            "步骤：打开设置；点击更新；重启应用",
            self.mod.clean_reply_text("步骤：1. 打开设置 2. 点击更新 3. 重启应用"),
        )

        # Code blocks, URLs, numbers and facts survive both preserve and flatten paths.
        base_text = (
            "步骤：\n"
            "1. 打开设置\n"
            "2. 访问 https://example.com/a?x=1&y=2 并记下 2027 年 3 月 5 日、金额 123456 元\n"
            "```python\n"
            "# keep comment\n"
            "print('hi')\n"
            "```\n"
        )
        preserved = self.mod.clean_reply_text(base_text, preserve_lists=True)
        flattened = self.mod.clean_reply_text(base_text)
        for output in (preserved, flattened):
            self.assertIn("https://example.com/a?x=1&y=2", output)
            self.assertIn("2027 年 3 月 5 日、金额 123456 元", output)
            self.assertIn("```python", output)
            self.assertIn("# keep comment", output)
            self.assertIn("print('hi')", output)
        self.assertIn("1. 打开设置", preserved)
        self.assertNotIn("1. 打开设置", flattened)

    def test_normal_replies_preserved_and_only_service_sentences_removed(self):
        self.assertFalse(any("当然可以" in pattern.pattern for pattern in self.mod._BOILERPLATE_PATTERNS))
        self.assertEqual(
            "当然可以！我帮你看看这个问题。",
            self.mod.clean_reply_text("当然可以！我帮你看看这个问题。"),
        )
        self.assertEqual("当然可以！", self.mod.clean_reply_text("当然可以！"))
        self.assertEqual(
            "好的。可以啊！那我们现在开始。",
            self.mod.clean_reply_text("好的。可以啊！那我们现在开始。"),
        )
        self.assertEqual(
            "好的，我帮你看看。",
            self.mod.clean_reply_text("好的，我帮你看看。希望这些对你有帮助！"),
        )
        self.assertEqual("", self.mod.clean_reply_text("希望这些对你有帮助"))
        self.assertEqual("", self.mod.clean_reply_text("希望这些对你有帮助！"))
        self.assertEqual(
            "以上是步骤。",
            self.mod.clean_reply_text("以上是步骤，希望这些对你有帮助。"),
        )
        self.assertEqual(
            "我帮你看看。",
            self.mod.clean_reply_text("我帮你看看，如果还有其他问题，请随时告诉我。"),
        )
        # Words inside body text are never removed by full-string replacement.
        body = "文档里把“希望这些对你有帮助”当作示例，正文不能删；也可以说“当然可以”。"
        self.assertEqual(body, self.mod.clean_reply_text(body))
        body2 = "这不是客服套话，“当然可以”和“好的”都只是正常接话。"
        self.assertEqual(body2, self.mod.clean_reply_text(body2))

        # Decorating hook keeps normal conversational replies intact.
        event = FakeEvent(text="帮我看看这个问题")
        req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(event, req))
        plain = Plain("当然可以！我帮你看看这个问题。")
        event.result = FakeResult([plain], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        self.assertEqual("当然可以！我帮你看看这个问题。", plain.text)

    def test_service_phrase_keeps_following_substantive_clause(self):
        # Reported P1 regressions: service clause followed by comma + real content must truncate only the service part.
        first = "如果还有其他问题，请随时告诉我，我下午三点前都在。"
        self.assertEqual("我下午三点前都在。", self.mod.clean_reply_text(first))
        second = "如果还有需要，随时告诉我，我马上帮你办"
        self.assertEqual("我马上帮你办", self.mod.clean_reply_text(second))
        # Same behavior through the decorating hook, including punctuation and without losing facts.
        self.assertEqual(
            "好的。我下午三点前都在。",
            self.mod.clean_reply_text("好的。如果还有其他问题，请随时告诉我，我下午三点前都在。"),
        )
        event = FakeEvent(text="明天怎么安排")
        req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(event, req))
        plain = Plain("会议改到周五。如果还有需要，随时告诉我，我马上帮你办。")
        event.result = FakeResult([plain], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        self.assertEqual("会议改到周五。我马上帮你办。", plain.text)

    def test_pure_ai_self_reference_disclaimer_removed_real_ai_mentions_kept(self):
        # Pure AI self-reference / disclaimer sentences are removed at sentence boundaries.
        self.assertEqual("", self.mod.clean_reply_text("作为一个 AI，我只是提供参考。"))
        self.assertEqual("", self.mod.clean_reply_text("作为一个人工智能，我只能提供参考。"))
        self.assertEqual("", self.mod.clean_reply_text("我只是一个 AI，仅供参考。"))
        self.assertEqual("", self.mod.clean_reply_text("作为 AI 助手，我只能提供一般性建议。"))
        self.assertEqual(
            "明天 9 点开会。",
            self.mod.clean_reply_text("明天 9 点开会。作为一个 AI，我只是提供参考。"),
        )
        self.assertEqual(
            "我下午三点前都在。",
            self.mod.clean_reply_text("作为一个 AI，我只是提供参考。如果还有其他问题，请随时告诉我，我下午三点前都在。"),
        )

        # Normal substantive sentences that mention AI are preserved verbatim.
        keep_cases = (
            "AI 可以帮我们整理资料。",
            "我平时用 AI 写代码。",
            "作为一个 AI，我帮你查了明天的天气：晴。",
            "作为一个 AI 产品，它的更新很快。",
            "这篇正文讨论 AI 的自我指涉，只是举例。",
            "我是 AI 工具的重度用户，今天试了新功能。",
            "这个回答里提到 AI，但不是自我指涉。",
        )
        for text in keep_cases:
            self.assertEqual(text, self.mod.clean_reply_text(text), text)

        # Decorating hook keeps facts while dropping a pure AI disclaimer sentence.
        event = FakeEvent(text="明天几点开会")
        req = FakeRequest("基础提示词")
        asyncio.run(self.plugin.inject_chat_style(event, req))
        plain = Plain("明天 9 点开会。作为一个 AI，我只是提供参考。")
        event.result = FakeResult([plain], llm=True)
        asyncio.run(self.plugin.polish_reply(event))
        self.assertEqual("明天 9 点开会。", plain.text)


if __name__ == "__main__":
    unittest.main(verbosity=2)
