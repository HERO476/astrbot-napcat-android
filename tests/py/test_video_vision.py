"""Behavior tests for the bundled video understanding plugin."""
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
PLUGIN_PATH = ROOT / "app/src/main/assets/runtime/presets/plugins/astrbot_plugin_video_vision/main.py"


class FakeEvent:
    def __init__(self, text="", messages=None, umo="napcat:FriendMessage:10001"):
        self.unified_msg_origin = umo
        self.message_str = text
        self._messages = list(messages) if messages is not None else []
        self.extras = {}

    def get_messages(self):
        return list(self._messages)

    def set_extra(self, key, value):
        self.extras[key] = value


class FakeRequest:
    def __init__(self, system_prompt="基础提示词"):
        self.system_prompt = system_prompt
        self.extra_user_content_parts = []


class FakeContext:
    def __init__(self, provider=None):
        self.provider = provider

    async def get_using_provider_async(self, umo=None):
        return self.provider


class VideoVisionBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.mod = load_plugin(PLUGIN_PATH, "video_vision_under_test")
        self.mod._resolve_binary = lambda name: name
        self.video_path = self.root / "sample.mp4"
        self.video_path.write_bytes(b"x" * 1048576)
        self.created_dirs = []
        self.orig_mkdtemp = tempfile.mkdtemp
        root = self.root

        def fake_mkdtemp(suffix=None, prefix=None, dir=None):
            directory = root / f"astrbot_video_{len(self.created_dirs)}"
            directory.mkdir(parents=True, exist_ok=True)
            self.created_dirs.append(directory)
            return str(directory)

        self.mod.tempfile.mkdtemp = fake_mkdtemp
        self.mod.VIDEO_PROCESSING_MARKER = self.root / "video-processing.json"
        self.marker_seen = []

    def tearDown(self):
        self.mod.tempfile.mkdtemp = self.orig_mkdtemp
        self.tmp.cleanup()

    def make_plugin(self, provider=None, calls=None, ffprobe_payload=None, frame_size=5004, fail=None):
        plugin = self.mod.VideoVision(FakeContext(provider))
        calls = calls if calls is not None else []
        payload = ffprobe_payload or {
            "format": {"duration": "12.0", "size": "1048576"},
            "streams": [{"width": 1280, "height": 720}],
        }

        async def fake_run(args, timeout):
            calls.append(list(args))
            if self.mod.VIDEO_PROCESSING_MARKER.exists():
                self.marker_seen.append(True)
            if fail is not None and fail(args):
                raise self.mod.VideoToolError("simulated decode failure")
            if str(args[0]).endswith("ffprobe"):
                return json.dumps(payload)
            output = Path(args[-1])
            output.write_bytes(b"\xff\xd8\xff\xe0" + b"x" * max(0, frame_size - 4))
            return ""

        plugin._run_command = fake_run
        return plugin, calls

    def test_video_detection_real_components_and_strict_placeholder(self):
        video = SimpleNamespace(type="Video", file="file:///tmp/a.mp4", url="")
        self.assertTrue(self.mod.event_has_video(FakeEvent(text="", messages=[video])))
        self.assertTrue(self.mod.event_has_video(FakeEvent(text="[视频]")))
        self.assertTrue(self.mod.event_has_video(FakeEvent(text="[CQ:video,file=a.mp4]")))
        self.assertTrue(self.mod.event_has_video(FakeEvent(text="", messages=[{"type": "video", "data": {"file": "/tmp/a.mp4"}}])))
        self.assertFalse(self.mod.event_has_video(FakeEvent(text="这段视频教程不错")))
        self.assertFalse(self.mod.event_has_video(FakeEvent(text="文档里写 [视频] 占位符")))
        self.assertFalse(self.mod.event_has_video(FakeEvent(text="", messages=[SimpleNamespace(type="Plain", text="[视频]")])))
        self.assertEqual([video], self.mod.event_video_components(FakeEvent(text="", messages=[video])))

    def test_frame_timestamps_count_and_ffmpeg_arguments(self):
        self.assertTrue(4 <= self.mod.frame_count_for_duration(5) <= 6)
        self.assertEqual(4, self.mod.frame_count_for_duration(5))
        self.assertEqual(5, self.mod.frame_count_for_duration(20))
        self.assertEqual(6, self.mod.frame_count_for_duration(120))
        self.assertEqual([10.0, 20.0, 30.0, 40.0, 50.0], self.mod.frame_timestamps(60, 5))
        self.assertEqual(5, len(self.mod.frame_timestamps(12, 5)))
        self.assertEqual([0.0], self.mod.frame_timestamps(0, 1))
        self.assertTrue(768 <= self.mod.MAX_EDGE <= 960)
        self.assertLessEqual(self.mod.MAX_TOTAL_FRAME_BYTES, 2 * 1024 * 1024)
        self.assertIn("min(896,iw)", self.mod.scale_filter(896))
        self.assertIn("min(896,ih)", self.mod.scale_filter(896))
        self.assertIn("min(768,iw)", self.mod.scale_filter(768))
        self.assertIn("min(960,iw)", self.mod.scale_filter(1200))

        probe = self.mod.build_ffprobe_args("/tmp/v.mp4", "ffprobe")
        self.assertEqual("ffprobe", probe[0])
        self.assertIn("-select_streams", probe)
        self.assertIn("v:0", probe)
        self.assertIn("format=duration,size:stream=width,height,duration", probe)
        self.assertIn("json", probe)
        frame = self.mod.build_ffmpeg_frame_args("/tmp/v.mp4", "/tmp/out.jpg", 10.5, max_edge=896, quality=5, binary="ffmpeg")
        self.assertEqual("ffmpeg", frame[0])
        self.assertIn("-nostdin", frame)
        self.assertEqual("10.500", frame[frame.index("-ss") + 1])
        self.assertEqual("1", frame[frame.index("-frames:v") + 1])
        self.assertIn("min(896,iw)", frame[frame.index("-vf") + 1])
        self.assertEqual("5", frame[frame.index("-q:v") + 1])
        self.assertIn("-an", frame)
        self.assertEqual("/tmp/out.jpg", frame[-1])

    def test_normal_video_extracts_uniform_temporary_frames_without_history(self):
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="", file_size=1048576)
        event = FakeEvent(messages=[video])
        provider = SimpleNamespace(provider_config={"modalities": ["text", "image", "tool_use"]})
        plugin, calls = self.make_plugin(provider)
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        frames = [p for p in req.extra_user_content_parts if getattr(p, "type", "") == "image_url" or hasattr(p, "image_url")]
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(5, len(frames))
        self.assertEqual(1, len(texts))
        metadata = texts[0].text
        self.assertTrue(metadata.startswith(self.mod.VIDEO_MARKER))
        self.assertIn("时长 12.0s", metadata)
        self.assertIn("1280x720", metadata)
        self.assertIn("1.00MB", metadata)
        self.assertIn("5 帧", metadata)
        self.assertTrue(all(getattr(p, "_no_save", False) for p in req.extra_user_content_parts))
        self.assertTrue(all(p.image_url.url.startswith("data:image/jpeg;base64,") for p in frames))
        # Original Video component stays intact; frames never enter event.messages.
        self.assertEqual([video], event.get_messages())
        self.assertTrue(event.extras.get("video_vision_processed"))
        self.assertEqual(5, event.extras.get("video_vision_frames"))
        ffmpeg_calls = [c for c in calls if str(c[0]).endswith("ffmpeg")]
        self.assertEqual(5, len(ffmpeg_calls))
        stamps = [c[c.index("-ss") + 1] for c in ffmpeg_calls]
        self.assertEqual(["2.000", "4.000", "6.000", "8.000", "10.000"], stamps)
        self.assertTrue(all("min(896,iw)" in c[c.index("-vf") + 1] for c in ffmpeg_calls))
        self.assertTrue(all("5" == c[c.index("-q:v") + 1] for c in ffmpeg_calls))
        # Temporary directory is removed after the request is prepared.
        self.assertTrue(all(not d.exists() for d in self.created_dirs))
        self.assertTrue(self.marker_seen)
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())

    def test_over_duration_first_frame_and_over_size_rejected(self):
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="", file_size=1048576)
        plugin, calls = self.make_plugin(
            SimpleNamespace(provider_config={"modalities": ["text", "image"]}),
            ffprobe_payload={"format": {"duration": "200.0", "size": "2097152"}, "streams": [{"width": 1920, "height": 1080}]},
        )
        event = FakeEvent(messages=[video])
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        frames = [p for p in req.extra_user_content_parts if hasattr(p, "image_url")]
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(1, len(frames))
        self.assertIn("超过限制", texts[0].text)
        self.assertIn("首帧", texts[0].text)
        self.assertIn("200.0s", texts[0].text)
        ffmpeg_calls = [c for c in calls if str(c[0]).endswith("ffmpeg")]
        self.assertEqual(1, len(ffmpeg_calls))
        self.assertEqual("0.000", ffmpeg_calls[0][ffmpeg_calls[0].index("-ss") + 1])

        big_video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="", file_size="60000000")
        plugin2, calls2 = self.make_plugin(SimpleNamespace(provider_config={"modalities": ["text", "image"]}))
        event2 = FakeEvent(messages=[big_video])
        req2 = FakeRequest()
        asyncio.run(plugin2.attach_video_frames(event2, req2))
        texts2 = [p for p in req2.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(0, len([p for p in req2.extra_user_content_parts if hasattr(p, "image_url")]))
        self.assertEqual(0, len(calls2))
        self.assertIn("50MB", texts2[0].text)
        self.assertIn("拒绝", texts2[0].text)
        self.assertEqual([big_video], event2.get_messages())
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())

    def test_decode_failure_fail_open_keeps_original_message_and_prompts(self):
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="")
        event = FakeEvent(messages=[video])
        plugin, calls = self.make_plugin(
            SimpleNamespace(provider_config={"modalities": ["text", "image"]}),
            fail=lambda args: str(args[0]).endswith("ffprobe"),
        )
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        frames = [p for p in req.extra_user_content_parts if hasattr(p, "image_url")]
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(0, len(frames))
        self.assertEqual(1, len(texts))
        self.assertIn("视频解码失败", texts[0].text)
        self.assertIn("无法查看", texts[0].text)
        self.assertEqual([video], event.get_messages())

        # ffmpeg failure after a successful probe is also fail-open.
        plugin2, _ = self.make_plugin(
            SimpleNamespace(provider_config={"modalities": ["text", "image"]}),
            fail=lambda args: str(args[0]).endswith("ffmpeg"),
        )
        event2 = FakeEvent(messages=[video])
        req2 = FakeRequest()
        asyncio.run(plugin2.attach_video_frames(event2, req2))
        texts2 = [p for p in req2.extra_user_content_parts if hasattr(p, "text")]
        self.assertIn("视频解码失败", texts2[0].text)
        self.assertEqual([video], event2.get_messages())
        self.assertTrue(all(not d.exists() for d in self.created_dirs))
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())

    def test_unsupported_model_gets_explicit_notice_without_frames(self):
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="")
        event = FakeEvent(messages=[video])
        plugin, calls = self.make_plugin(SimpleNamespace(provider_config={"modalities": ["text", "tool_use"]}))
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        self.assertEqual(0, len(calls))
        self.assertEqual(0, len([p for p in req.extra_user_content_parts if hasattr(p, "image_url")]))
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(1, len(texts))
        self.assertIn("当前模型不支持图片", texts[0].text)
        self.assertTrue(event.extras.get("video_vision_unsupported"))
        self.assertEqual([video], event.get_messages())

    def test_frame_budget_falls_back_to_lower_quality_and_cleans_temp(self):
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="")
        event = FakeEvent(messages=[video])
        provider = SimpleNamespace(provider_config={"modalities": ["text", "image"]})
        plugin = self.mod.VideoVision(FakeContext(provider))
        calls = []

        async def fake_run(args, timeout):
            calls.append(list(args))
            if self.mod.VIDEO_PROCESSING_MARKER.exists():
                self.marker_seen.append(True)
            if str(args[0]).endswith("ffprobe"):
                return json.dumps({"format": {"duration": "12.0", "size": "1048576"}, "streams": [{"width": 1280, "height": 720}]})
            quality = args[args.index("-q:v") + 1]
            output = Path(args[-1])
            size = 400_000 if quality == "5" else 10_000
            output.write_bytes(b"\xff\xd8\xff\xe0" + b"y" * (size - 4))
            return ""

        plugin._run_command = fake_run
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        frames = [p for p in req.extra_user_content_parts if hasattr(p, "image_url")]
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(5, len(frames))
        self.assertIn("降质", texts[0].text)
        ffmpeg_calls = [c for c in calls if str(c[0]).endswith("ffmpeg")]
        self.assertEqual(10, len(ffmpeg_calls))
        fallback_calls = ffmpeg_calls[5:]
        self.assertTrue(all("min(768,iw)" in c[c.index("-vf") + 1] for c in fallback_calls))
        self.assertTrue(all("8" == c[c.index("-q:v") + 1] for c in fallback_calls))
        self.assertTrue(all(not d.exists() for d in self.created_dirs))


    def test_declared_over_size_is_rejected_before_download(self):
        converted = []
        class RemoteVideo:
            type = "Video"
            file = "https://example.com/huge.mp4"
            url = "https://example.com/huge.mp4"
            file_size = 60_000_000
            async def convert_to_file_path(self):
                converted.append(True)
                raise AssertionError("must not download a declared oversize video")
        video = RemoteVideo()
        event = FakeEvent(messages=[video])
        plugin, calls = self.make_plugin(SimpleNamespace(provider_config={"modalities": ["text", "image"]}))
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        self.assertEqual([], converted)
        self.assertEqual([], calls)
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(1, len(texts))
        self.assertIn("超过 50MB", texts[0].text)
        self.assertIn("拒绝", texts[0].text)
        self.assertIn("未下载", texts[0].text)
        self.assertEqual(0, len([p for p in req.extra_user_content_parts if hasattr(p, "image_url")]))
        self.assertEqual([video], event.get_messages())
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())

    def test_url_temp_media_is_cleaned_in_finally_even_on_failure(self):
        temp_dir = self.root / "astrbot" / "data" / "temp"
        temp_dir.mkdir(parents=True, exist_ok=True)
        temp_file = temp_dir / "media_video_downloaded.mp4"
        temp_file.write_bytes(b"downloaded-video")
        class RemoteVideo:
            type = "Video"
            file = "https://example.com/v.mp4"
            url = "https://example.com/v.mp4"
            file_size = 1024
            async def convert_to_file_path(self):
                return str(temp_file)
        video = RemoteVideo()
        event = FakeEvent(messages=[video])
        plugin, calls = self.make_plugin(SimpleNamespace(provider_config={"modalities": ["text", "image"]}))
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        self.assertEqual(5, len([p for p in req.extra_user_content_parts if hasattr(p, "image_url")]))
        self.assertFalse(temp_file.exists())

        # Failure path also removes the downloaded temp file and processing marker.
        temp_file.write_bytes(b"downloaded-video-2")
        event2 = FakeEvent(messages=[video])
        plugin2, _ = self.make_plugin(
            SimpleNamespace(provider_config={"modalities": ["text", "image"]}),
            fail=lambda args: str(args[0]).endswith("ffprobe"),
        )
        req2 = FakeRequest()
        asyncio.run(plugin2.attach_video_frames(event2, req2))
        texts2 = [p for p in req2.extra_user_content_parts if hasattr(p, "text")]
        self.assertIn("视频解码失败", texts2[0].text)
        self.assertFalse(temp_file.exists())
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())
        self.assertEqual([video], event2.get_messages())

    def test_declared_small_but_actual_over_50mb_is_rejected_and_cleaned(self):
        plugin, fake_run = self.make_plugin()
        tmp = self.root
        media_dir = tmp / "astrbot" / "data" / "temp"
        media_dir.mkdir(parents=True)
        temp_media = media_dir / "media_video_big_download"
        with temp_media.open("wb") as handle:
            handle.truncate(51 * 1024 * 1024)
        self.assertTrue(self.mod._is_astrbot_media_temp(str(temp_media)))

        async def convert():
            return str(temp_media)

        component = SimpleNamespace(
            type="video",
            file="https://example.com/video.mp4",
            file_size=10 * 1024 * 1024,
            convert_to_file_path=convert,
        )
        parts, frames = asyncio.run(plugin._process_one_video(component, 0))
        self.assertEqual(0, frames)
        self.assertEqual([], fake_run)
        text = parts[0].text
        self.assertIn("超过 50MB", text)
        self.assertIn("实际大小", text)
        self.assertIn("已清理临时下载文件", text)
        self.assertFalse(temp_media.exists())

    def test_marker_count_is_serialized_and_decremented_on_cancel_or_error(self):
        plugin, _ = self.make_plugin()
        calls = []
        original_sync = plugin._sync_video_marker

        async def tracking_sync():
            calls.append(plugin._active_video_jobs)
            await original_sync()

        plugin._sync_video_marker = tracking_sync

        async def boom(components):
            await asyncio.sleep(0)
            raise RuntimeError("processing failed")

        plugin._process_videos = boom
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="")
        event = FakeEvent(messages=[video])
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        self.assertEqual(0, plugin._active_video_jobs)
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())
        self.assertIn(1, calls)
        self.assertIn(0, calls)

        # Cancellation during marker write must still decrement and clear the marker.
        plugin._process_videos = lambda components: asyncio.sleep(0)
        started = asyncio.Event()
        original_sync2 = original_sync

        async def cancel_mid_sync():
            calls.append(plugin._active_video_jobs)
            if plugin._active_video_jobs == 1:
                started.set()
                await asyncio.sleep(10)
            await original_sync2()

        plugin._sync_video_marker = cancel_mid_sync
        async def run_cancel():
            task = asyncio.create_task(plugin.attach_video_frames(event, FakeRequest()))
            await started.wait()
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
        asyncio.run(run_cancel())
        self.assertEqual(0, plugin._active_video_jobs)
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())

    def test_file_token_without_url_gets_clear_notice(self):
        token = SimpleNamespace(type="Video", file="ABCDEF0123456789", url="")
        event = FakeEvent(messages=[token])
        plugin, calls = self.make_plugin(SimpleNamespace(provider_config={"modalities": ["text", "image"]}))
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        self.assertEqual([], calls)
        texts = [p for p in req.extra_user_content_parts if hasattr(p, "text")]
        self.assertEqual(1, len(texts))
        self.assertIn("令牌", texts[0].text)
        self.assertIn("URL", texts[0].text)
        self.assertEqual([token], event.get_messages())
        self.assertFalse(self.mod.VIDEO_PROCESSING_MARKER.exists())

    def test_trim_frames_to_budget_and_timeout_cancel_support(self):
        frames = [b"a" * 600_000, b"b" * 600_000, b"c" * 600_000]
        trimmed = self.mod.trim_frames_to_budget(frames, 1_500_000)
        self.assertEqual(2, len(trimmed))
        self.assertEqual([], self.mod.trim_frames_to_budget([b"x" * 2_000_000], 1_500_000))

        plugin = self.mod.VideoVision(FakeContext())
        start = time.monotonic()
        with self.assertRaises(self.mod.VideoToolError):
            asyncio.run(plugin._run_command([sys.executable, "-c", "import time; time.sleep(5)"], 0.05))
        self.assertLess(time.monotonic() - start, 3.0)

    def test_inbound_video_never_removed_and_original_messages_unchanged(self):
        video = SimpleNamespace(type="Video", file=str(self.video_path), path=str(self.video_path), url="")
        plain = SimpleNamespace(type="Plain", text="看看这个视频")
        event = FakeEvent(text="看看这个视频", messages=[video, plain])
        plugin, _ = self.make_plugin(SimpleNamespace(provider_config={"modalities": ["text", "image"]}))
        req = FakeRequest()
        asyncio.run(plugin.attach_video_frames(event, req))
        self.assertEqual([video, plain], event.get_messages())
        self.assertIs(video, event.get_messages()[0])


if __name__ == "__main__":
    unittest.main(verbosity=2)
