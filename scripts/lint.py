#!/usr/bin/env python3
"""Lightweight repository lint checks used by PR CI."""
import json
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
errors = []

def tracked_files():
    out = subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT)
    return [ROOT / p for p in out.decode("utf-8").split("\0") if p]

def read_text(path):
    try:
        return path.read_text(encoding="utf-8")
    except (UnicodeDecodeError, OSError):
        return None

# 1. merge conflict markers and personal absolute paths in tracked text files
for path in tracked_files():
    if not path.is_file() or path.is_symlink():
        continue
    text = read_text(path)
    if text is None:
        continue
    for i, line in enumerate(text.splitlines(), 1):
        if line.startswith(("<<<<<<< ", "=======", ">>>>>>> ")):
            errors.append(f"{path.relative_to(ROOT)}:{i}: merge conflict marker")
        if "/home/sunny" in line or "Documents/dh-vk2026" in line:
            errors.append(f"{path.relative_to(ROOT)}:{i}: personal absolute path")

# 2. shell syntax
for path in tracked_files():
    if path.suffix == ".sh" and path.is_file():
        r = subprocess.run(["bash", "-n", str(path)], capture_output=True, text=True)
        if r.returncode != 0:
            errors.append(f"{path.relative_to(ROOT)}: bash -n failed: {r.stderr.strip()}")

# 3. lang JSON validity and title branding
lang_dir = ROOT / "coreSubProjects/core/src/main/resources/assets/rawvk/lang"
if not lang_dir.is_dir():
    errors.append("missing coreSubProjects lang directory (checkout submodules recursively)")
else:
    lang_files = sorted(lang_dir.glob("*.json"))
    if len(lang_files) != 188:
        errors.append(f"expected 188 lang files, found {len(lang_files)}")
    for path in lang_files:
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except Exception as exc:
            errors.append(f"{path.relative_to(ROOT)}: invalid JSON: {exc}")
            continue
        if data.get("distanthorizons.title") != "RawVK":
            errors.append(f"{path.relative_to(ROOT)}: distanthorizons.title is not RawVK")

# 4. workflow YAML syntax
try:
    import yaml
except ImportError:
    errors.append("PyYAML is not installed (pip install pyyaml)")
else:
    for path in sorted((ROOT / ".github/workflows").glob("*.y*ml")):
        try:
            yaml.safe_load(path.read_text(encoding="utf-8"))
        except Exception as exc:
            errors.append(f"{path.relative_to(ROOT)}: invalid YAML: {exc}")

if errors:
    for e in errors:
        print(f"lint: {e}", file=sys.stderr)
    sys.exit(1)
print("lint: ok")