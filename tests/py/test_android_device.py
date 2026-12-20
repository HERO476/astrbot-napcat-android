"""Behavior tests for android-device.py AI refusal flags."""
import contextlib
import io
import os
import runpy
import socket
import subprocess
import sys
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
DEVICE_PATH = ROOT / "app/src/main/assets/runtime/device/android-device.py"
FLAGS = ("ASTRBOT_MANAGER_AI_DENY_DEVICE", "ASTRBOT_MANAGER_OWNED_SERVICE")


class AndroidDeviceBehaviorTest(unittest.TestCase):
    def test_refuses_both_ai_flags_without_socket(self):
        for flag in FLAGS:
            with self.subTest(flag=flag):
                env = os.environ.copy()
                for name in FLAGS:
                    env.pop(name, None)
                env[flag] = "1"

                # 1) Real subprocess: exit code 1 and refusal message.
                result = subprocess.run(
                    [sys.executable, str(DEVICE_PATH), "info"],
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(result.returncode, 1)
                self.assertIn("Refused: AI/AstrBot may not use the Android device bridge", result.stderr)
                self.assertNotIn("Device access is disabled", result.stderr)

                # 2) In-process with socket.socket poisoned: the refusal happens before any socket creation.
                socket_calls = []

                def forbidden_socket(*args, **kwargs):
                    socket_calls.append((args, kwargs))
                    raise AssertionError("socket.socket must not be called for AI callers")

                old_env = os.environ.copy()
                old_argv = sys.argv[:]
                stderr = io.StringIO()
                try:
                    os.environ.clear()
                    os.environ.update(env)
                    sys.argv = [str(DEVICE_PATH), "info"]
                    with mock.patch.object(socket, "socket", forbidden_socket):
                        with contextlib.redirect_stderr(stderr):
                            with self.assertRaises(SystemExit) as caught:
                                runpy.run_path(str(DEVICE_PATH), run_name="__main__")
                    self.assertEqual(caught.exception.code, 1)
                    self.assertIn("Refused: AI/AstrBot", stderr.getvalue())
                    self.assertEqual(socket_calls, [])
                finally:
                    os.environ.clear()
                    os.environ.update(old_env)
                    sys.argv = old_argv


if __name__ == "__main__":
    unittest.main(verbosity=2)
