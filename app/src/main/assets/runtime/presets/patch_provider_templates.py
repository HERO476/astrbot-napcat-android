#!/usr/bin/env python3
"""Add the OpenCode / CommandCode brand entries to AstrBot's provider dropdown.

AstrBot 4.x renders "新建模型提供商" from the hard-coded
``CONFIG_METADATA_2["provider_group"]["metadata"]["provider"]["config_template"]`` dict in
``astrbot/core/config/default.py``. This script inserts the four preset entries into that dict and
nothing else:

* the target dict is located with ``ast`` (no regex on a 300 KB file);
* the file is parsed again after editing and ``compile()``-ed before it is written;
* the previous file is kept as ``default.py.presets-backup`` so ``--restore`` is always possible;
* ``# astrbot-presets:opencode-commandcode`` marks the patch, which makes the operation idempotent
  and lets the app detect that an AstrBot upgrade replaced the file.

Modes: (default) apply, ``--check``, ``--restore``.
"""

from __future__ import annotations

import argparse
import ast
import json
import os
import shutil
import sys
from pathlib import Path

MARKER = "# astrbot-presets:opencode-commandcode"
SNIPPET = Path(__file__).resolve().parent / "config-template-snippet.json"
RELATIVE = Path("astrbot/core/config/default.py")


def template_node(tree: ast.Module):
    for node in tree.body:
        if isinstance(node, ast.Assign):
            targets = node.targets
        elif isinstance(node, ast.AnnAssign):
            targets = [node.target]
        else:
            continue
        if not any(isinstance(t, ast.Name) and t.id == "CONFIG_METADATA_2" for t in targets):
            continue
        current = node.value
        for key in ("provider_group", "metadata", "provider", "config_template"):
            found = None
            if isinstance(current, ast.Dict):
                for name, value in zip(current.keys, current.values):
                    if isinstance(name, ast.Constant) and name.value == key:
                        found = value
                        break
            if found is None:
                return None
            current = found
        return current if isinstance(current, ast.Dict) else None
    return None


def line_starts(text: str) -> list[int]:
    starts = [0]
    for index, char in enumerate(text):
        if char == "\n":
            starts.append(index + 1)
    return starts


def offset(starts: list[int], line: int, column: int) -> int:
    return starts[line - 1] + column


def indent_of(text: str, starts: list[int], line: int) -> str:
    start = starts[line - 1]
    end = text.find("\n", start)
    return text[start:end][: len(text[start:end]) - len(text[start:end].lstrip())]


def python_literal(value, base_indent: str) -> str:
    text = json.dumps(value, ensure_ascii=False, indent=2)
    text = text.replace(": true", ": True").replace(": false", ": False").replace(": null", ": None")
    return "\n".join(base_indent + row for row in text.splitlines())


def build_entries(snippet: dict, base_indent: str) -> str:
    rows = []
    for name, entry in snippet.items():
        if name.startswith("_"):
            continue
        body = python_literal(entry, base_indent)
        rows.append(f'{base_indent}"{name}": ' + body.lstrip())
    # Always close with a comma: when the dict ends with **unpacking the next token is `**`, and
    # without the comma Python would parse `"key": {...} ** EXTRA` as a power operation.
    return ",\n".join(rows) + ","


def apply(path: Path, snippet: dict) -> dict:
    text = path.read_text(encoding="utf-8")
    if MARKER in text:
        return {"status": "already", "path": str(path)}
    tree = ast.parse(text)
    node = template_node(tree)
    if node is None or not node.keys:
        raise RuntimeError("provider config_template not found in default.py")
    starts = line_starts(text)
    # A dict may end with **unpacking (keys[i] is None); anchor on the last literal key instead.
    anchors = [(key, value) for key, value in zip(node.keys, node.values)
               if isinstance(key, ast.Constant) and isinstance(key.value, str)]
    if not anchors:
        raise RuntimeError("provider config_template has no literal keys")
    last_key, last_value = anchors[-1]
    base_indent = indent_of(text, starts, last_key.lineno)
    end = offset(starts, last_value.end_lineno, last_value.end_col_offset)
    tail = text[end:]
    entries = build_entries(snippet, base_indent)
    if tail.lstrip().startswith(","):
        comma = end + tail.index(",")
        new_text = text[:comma + 1] + f"\n{base_indent}{MARKER}\n{entries}" + text[comma + 1:]
    else:
        new_text = text[:end] + f",\n{base_indent}{MARKER}\n{entries}" + text[end:]
    new_tree = ast.parse(new_text)
    new_node = template_node(new_tree)
    if new_node is None:
        raise RuntimeError("patched file no longer exposes the template dict")
    added = [key.value for key in new_node.keys if isinstance(key, ast.Constant) and isinstance(key.value, str)]
    missing = [name for name in snippet if not name.startswith("_") and name not in added]
    if missing:
        raise RuntimeError(f"inserted keys missing after edit: {missing}")
    compile(new_text, str(path), "exec")
    backup = path.with_suffix(path.suffix + ".presets-backup")
    if not backup.is_file():
        shutil.copy2(path, backup)
    temporary = path.with_suffix(path.suffix + ".presets-new")
    temporary.write_text(new_text, encoding="utf-8")
    os.replace(temporary, path)
    return {"status": "applied", "path": str(path), "backup": str(backup),
            "entries": [name for name in snippet if not name.startswith("_")]}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--astrbot-root", default="/opt/astrbot")
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--restore", action="store_true")
    args = parser.parse_args()
    path = Path(args.astrbot_root) / RELATIVE
    backup = path.with_suffix(path.suffix + ".presets-backup")
    if not path.is_file():
        print("PRESET_RESULT " + json.dumps({"status": "missing", "path": str(path)}), flush=True)
        return 3
    if args.check:
        present = MARKER in path.read_text(encoding="utf-8", errors="replace")
        print("PRESET_RESULT " + json.dumps({"status": "applied" if present else "absent"}), flush=True)
        return 0 if present else 4
    if args.restore:
        if not backup.is_file():
            print("PRESET_RESULT " + json.dumps({"status": "no-backup"}), flush=True)
            return 5
        shutil.copy2(backup, path)
        print("PRESET_RESULT " + json.dumps({"status": "restored", "path": str(path)}), flush=True)
        return 0
    try:
        result = apply(path, json.loads(SNIPPET.read_text(encoding="utf-8")))
    except Exception as error:
        print("PRESET_RESULT " + json.dumps({"status": "failed", "reason": str(error)[:300]}), flush=True)
        return 6
    print("PRESET_RESULT " + json.dumps(result), flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
