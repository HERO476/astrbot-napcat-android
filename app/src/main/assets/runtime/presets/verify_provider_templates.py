#!/usr/bin/env python3
"""Confirm the patched AstrBot config metadata is importable and exposes the new entries.

Exit codes:
  0 patched and valid
  3 cannot import astrbot at all (verification unavailable, keep the edit)
  4 the module imports but the preset entries are missing or not dicts (must roll back)
"""

import json
import os
import sys

sys.path.insert(0, os.environ.get("ASTRBOT_PRESET_SRC", "/opt/astrbot"))

KEYS = ["OpenCode（OpenAI 兼容）", "OpenCode（Anthropic 兼容）",
        "CommandCode（OpenAI 兼容）", "CommandCode（Anthropic 兼容）"]


def report(status, code, **extra):
    print("PRESET_VERIFY " + json.dumps({"status": status, **extra}, ensure_ascii=False), flush=True)
    return code


try:
    import astrbot  # noqa: F401 - availability probe only
except Exception as error:  # noqa: BLE001
    sys.exit(report("unavailable", 3, reason=str(error)[:200]))

# A broken patch (for example a missing comma before **unpacking) fails here, not just in ast.
try:
    from astrbot.core.config.default import CONFIG_METADATA_2 as metadata
except Exception as error:  # noqa: BLE001
    sys.exit(report("broken", 4, reason=f"{type(error).__name__}: {error}"[:240]))

try:
    template = metadata["provider_group"]["metadata"]["provider"]["config_template"]
except Exception as error:  # noqa: BLE001
    sys.exit(report("broken", 4, reason=f"config_template missing: {error}"[:240]))

missing = [key for key in KEYS if key not in template]
wrong = [key for key in KEYS if key in template and not isinstance(template[key], dict)]
if missing or wrong:
    sys.exit(report("invalid", 4, missing=missing, wrong=wrong))

print("PRESET_VERIFY " + json.dumps(
    {"status": "ok", "count": len(template), "entries": KEYS}, ensure_ascii=False), flush=True)
sys.exit(0)
