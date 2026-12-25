"""Behavior tests for the non-blocking android connection observer plugin."""
import asyncio
import json
import os
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
from astrbot_stubs import load_plugin  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_PATH = ROOT / "app/src/main/assets/observer/main.py"


class FakePlatform:
    def __init__(self, config, bot=None, status="running"):
        self.config = config
        self.bot = bot
        self.status = SimpleNamespace(value=status)


class FakePlatformManager:
    def __init__(self, platforms):
        self._platforms = platforms

    def get_insts(self):
        return list(self._platforms)


class FakeContext:
    def __init__(self, platforms):
        self.platform_manager = FakePlatformManager(platforms)


class ObserverBehaviorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.mod = load_plugin(PLUGIN_PATH, "android_observer_under_test")
        self.config_path = self.root / "cmd_config.json"
        self.config_path.write_text(json.dumps({
            "platform": [
                {
                    "id": "napcat",
                    "type": "aiocqhttp",
                    "enable": True,
                    "ws_reverse_host": "127.0.0.1",
                    "ws_reverse_port": 6199,
                    "ws_reverse_token": "secret-token",
                },
                {
                    "id": "qq-official",
                    "type": "qq_official",
                    "enable": True,
                },
            ],
        }), encoding="utf-8")
        self.mod.CONFIG_PATH = self.config_path
        self.mod.ONEBOT_TARGET = self.root / "onebot-observation.json"
        self.mod.PLATFORM_TARGET = self.root / "platform-observation.json"
        self.mod.OBSERVE_INTERVAL_SECONDS = 0.01
        self.mod.FULL_SCAN_INTERVAL_SECONDS = 10.0
        ws = object()
        self.bot = SimpleNamespace(
            _wsr_api_clients={"123456": ws},
            _wsr_event_clients={ws},
        )
        self.platforms = [
            FakePlatform({
                "id": "napcat",
                "type": "aiocqhttp",
                "enable": True,
                "ws_reverse_host": "127.0.0.1",
                "ws_reverse_port": 6199,
                "ws_reverse_token": "secret-token",
            }, bot=self.bot),
            FakePlatform({"id": "qq-official", "type": "qq_official", "enable": True}, status="running"),
        ]
        self.plugin = self.mod.AndroidConnectionObserver(FakeContext(self.platforms))
        with mock.patch.dict(os.environ, {"ASTRBOT_MANAGER_OBSERVATION_NONCE": ""}):
            asyncio.run(self.plugin.initialize())
        self.plugin.nonce = "test-nonce"

    def tearDown(self):
        self.tmp.cleanup()

    def test_observe_once_uses_worker_thread_and_writes_atomic_snapshots(self):
        main_thread = threading.get_ident()
        worker_threads = []
        version_calls = []
        original_collect = self.mod.AndroidConnectionObserver._collect_and_write
        original_query = self.mod._query_aiocqhttp_supported

        def collect_wrapper(*args, **kwargs):
            worker_threads.append(threading.get_ident())
            return original_collect(*args, **kwargs)

        def query_wrapper():
            worker_threads.append(threading.get_ident())
            version_calls.append(1)
            return True

        self.mod._query_aiocqhttp_supported = query_wrapper
        self.mod.AndroidConnectionObserver._collect_and_write = collect_wrapper
        try:
            asyncio.run(self.plugin.observe_once())
            self.assertEqual(1, len(version_calls))
            self.assertTrue(worker_threads)
            self.assertTrue(all(thread_id != main_thread for thread_id in worker_threads))

            onebot = json.loads(self.mod.ONEBOT_TARGET.read_text(encoding="utf-8"))
            self.assertEqual(1, onebot["schema"])
            self.assertEqual("test-nonce", onebot["nonce"])
            self.assertEqual(1, len(onebot["adapters"]))
            adapter = onebot["adapters"][0]
            self.assertTrue(adapter["supported"])
            self.assertEqual([self.mod.digest("test-nonce", "123456")], adapter["universal"])
            self.assertFalse(adapter["partial"])
            self.assertNotIn("secret-token", self.mod.ONEBOT_TARGET.read_text(encoding="utf-8"))

            platform_obs = json.loads(self.mod.PLATFORM_TARGET.read_text(encoding="utf-8"))
            self.assertEqual("test-nonce", platform_obs["nonce"])
            self.assertEqual(1, len(platform_obs["adapters"]))
            self.assertEqual("running", platform_obs["adapters"][0]["status"])
            expected_digest = self.mod.hashlib.sha256(
                ("test-nonce:").encode() + self.config_path.read_bytes()
            ).hexdigest()
            self.assertEqual(expected_digest, platform_obs["configDigest"])
            self.assertFalse(self.mod.ONEBOT_TARGET.with_suffix(".tmp").exists())
            self.assertFalse(self.mod.PLATFORM_TARGET.with_suffix(".tmp").exists())

            # Version lookup is cached once; unchanged config is not re-read on the next cycle.
            asyncio.run(self.plugin.observe_once())
            self.assertEqual(1, len(version_calls))
        finally:
            self.mod.AndroidConnectionObserver._collect_and_write = original_collect
            self.mod._query_aiocqhttp_supported = original_query

    def test_config_full_read_is_cached_and_refreshes_when_file_changes(self):
        read_count = []
        original_read = self.mod._read_config_bytes

        def read_wrapper():
            read_count.append(1)
            return original_read()

        self.mod._read_config_bytes = read_wrapper
        self.mod._query_aiocqhttp_supported = lambda: True
        try:
            asyncio.run(self.plugin.observe_once())
            asyncio.run(self.plugin.observe_once())
            self.assertEqual(1, len(read_count))
            # Change file size so the mtime/size guard triggers a fresh read.
            self.config_path.write_text(self.config_path.read_text(encoding="utf-8") + "\n", encoding="utf-8")
            asyncio.run(self.plugin.observe_once())
            self.assertEqual(2, len(read_count))
        finally:
            self.mod._read_config_bytes = original_read

    def test_platform_failure_does_not_prevent_onebot_snapshot_and_observe_logs_only(self):
        self.mod._query_aiocqhttp_supported = lambda: True
        original_platform = self.mod.AndroidConnectionObserver._write_platform_observation
        self.mod.AndroidConnectionObserver._write_platform_observation = lambda *a, **k: (_ for _ in ()).throw(RuntimeError("boom"))
        try:
            with self.assertRaises(RuntimeError):
                asyncio.run(self.plugin.observe_once())
            self.assertTrue(self.mod.ONEBOT_TARGET.is_file())
            # The long-running loop catches failures and only logs; it never propagates into AstrBot.
            calls = []
            async def failing_once():
                calls.append(1)
                raise RuntimeError("worker failure")
            self.plugin.observe_once = failing_once
            async def run_loop():
                task = asyncio.create_task(self.plugin.observe())
                await asyncio.sleep(0.03)
                task.cancel()
                try:
                    await task
                except asyncio.CancelledError:
                    pass
            asyncio.run(run_loop())
            self.assertGreaterEqual(len(calls), 1)
        finally:
            self.mod.AndroidConnectionObserver._write_platform_observation = original_platform


if __name__ == "__main__":
    unittest.main(verbosity=2)
