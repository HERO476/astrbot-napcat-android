#!/usr/bin/env python3
"""Generate ASTP delta patches for a GitHub Release (at most the latest 3 baselines).

Usage:
  python3 tools/delta/generate_release_patches.py \
    --target-version 1.0.31 --target-code 131 \
    --target-apk /path/BanXing-1.0.31-arm64-v8a.apk \
    --base 1.0.30=/path/BanXing-1.0.30-arm64-v8a.apk \
    --base 1.0.29=/path/BanXing-1.0.29-arm64-v8a.apk \
    --base 1.0.28=/path/BanXing-1.0.28-arm64-v8a.apk \
    --output-dir /path/patches [--verify]

Outputs flat GitHub Release assets:
  - BanXing-<base>-to-<target>-arm64-v8a.astp
  - patches.json (schema/baseVersion/patchAsset/patchSha256/patchSize/targetApkSha256)
Only the 3 newest base versions are kept, per DeltaUpdatePolicy.MAX_BASELINE_PATCHES.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAX_BASELINES = 3


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def version_key(version: str):
    parts = []
    for piece in version.split("."):
        match = re.match(r"(\d+)", piece)
        parts.append(int(match.group(1)) if match else 0)
    return tuple(parts)


def normalize_version(raw: str) -> str:
    return raw.strip().lstrip("vV")


def run_tool(tool_args: str) -> str:
    command = ["./gradlew", "-q", ":core:deltaPatchTool", f"--args={tool_args}"]
    result = subprocess.run(command, cwd=ROOT, text=True, capture_output=True)
    if result.returncode != 0:
        raise RuntimeError(f"deltaPatchTool failed: {result.stdout}\n{result.stderr}")
    return (result.stdout + "\n" + result.stderr).strip()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--target-version", required=True)
    parser.add_argument("--target-code", type=int, required=True)
    parser.add_argument("--target-apk", required=True)
    parser.add_argument("--base", action="append", default=[], required=True, help="VERSION=APK_PATH")
    parser.add_argument("--output-dir", required=True)
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()

    target_version = normalize_version(args.target_version)
    target_apk = Path(args.target_apk).resolve()
    if not target_apk.is_file():
        raise SystemExit(f"target APK missing: {target_apk}")
    baselines = []
    for raw in args.base:
        if "=" not in raw:
            raise SystemExit(f"bad --base (expected VERSION=APK): {raw}")
        version, path = raw.split("=", 1)
        version = normalize_version(version)
        apk = Path(path).resolve()
        if not apk.is_file():
            raise SystemExit(f"base APK missing for {version}: {apk}")
        baselines.append((version, apk))
    # Newest versions first, one per base version, keep at most the latest 3.
    unique = {}
    for version, apk in baselines:
        unique[version] = apk
    selected = sorted(unique.items(), key=lambda item: version_key(item[0]), reverse=True)[:MAX_BASELINES]
    if not selected:
        raise SystemExit("no baselines selected")

    output_dir = Path(args.output_dir).resolve()
    output_dir.mkdir(parents=True, exist_ok=True)
    target_sha = sha256_file(target_apk)
    entries = []
    for base_version, base_apk in selected:
        asset_name = f"BanXing-{base_version}-to-{target_version}-arm64-v8a.astp"
        patch_path = output_dir / asset_name
        create_out = run_tool(f"create {base_apk} {target_apk} {patch_path}")
        header_target = re.search(r"targetSha256=([0-9a-f]{64})", create_out)
        if not header_target or header_target.group(1) != target_sha:
            raise RuntimeError(f"patch header target SHA mismatch for {base_version}: {create_out}")
        if args.verify:
            with tempfile.TemporaryDirectory(dir=output_dir) as tmp:
                out_apk = Path(tmp) / "reconstructed.apk"
                verify_out = run_tool(f"apply {base_apk} {patch_path} {out_apk} {target_sha}")
                if "expectedMatched=true" not in verify_out:
                    raise RuntimeError(f"patch verification failed for {base_version}: {verify_out}")
                print(f"VERIFIED {base_version}->{target_version} patch={patch_path.name} bytes={patch_path.stat().st_size}")
        entries.append(
            {
                "baseVersion": base_version,
                "patchAsset": asset_name,
                "patchSha256": sha256_file(patch_path),
                "patchSize": patch_path.stat().st_size,
                "targetApkSha256": target_sha,
            }
        )
    manifest = {
        "schema": 1,
        "targetVersion": target_version,
        "targetVersionCode": args.target_code,
        "targetApkSha256": target_sha,
        "patches": entries,
    }
    (output_dir / "patches.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(manifest, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
