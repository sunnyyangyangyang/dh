#!/usr/bin/env python3
"""PR-scoped lint for RawVK.

Java files changed by the pull request are checked with Checkstyle. The
repository uses the Manifold preprocessor (#if/#elif/#else/#endif), which
Checkstyle cannot parse directly, so the active branches for the configured
Minecraft version are selected first while preserving line numbers. Only
diagnostics on lines added or modified by the PR are reported.

Slang shaders are compiled with slangc exactly like the Gradle build, but with
warnings promoted to errors. A changed .slangh header or included .slang file
causes every entry-point shader that (transitively) includes it to be checked.
"""
from __future__ import annotations

import collections
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
SHADER_DIR = "fabric/src/main/slang"
SLANG_FLAGS = [
    "-target", "spirv",
    "-emit-spirv-directly",
    "-profile", "spirv_1_5",
    "-capability", "spvDescriptorHeapEXT",
    "-O2",
    "-Wall",
    "-warnings-as-errors", "all",
    "-warnings-disable", "41012",
]
HUNK_RE = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")
DIRECTIVE_RE = re.compile(r"#\s*(if|elif|else|endif)\b")
INCLUDE_RE = re.compile(r'^\s*#include\s+"([^"]+)"')
TOKEN_RE = re.compile(r"\s*(?:(&&|\|\||==|!=|<=|>=|<|>|!|\(|\))|([A-Za-z_][A-Za-z0-9_]*)|(\d+))")


class LintError(Exception):
    pass


def run_git(*args):
    proc = subprocess.run(["git", *args], cwd=ROOT, capture_output=True, text=True)
    if proc.returncode != 0:
        raise LintError("git %s failed: %s" % (" ".join(args), (proc.stderr or proc.stdout).strip()))
    return proc


def changed_lines(base, head):
    """Map repo-relative paths to the new-file line ranges changed in base..head."""
    proc = run_git("diff", "--unified=0", "--no-color", "--no-ext-diff", "--diff-filter=ACMR", base, head)
    ranges = {}
    current = None
    in_hunk = False
    for line in proc.stdout.splitlines():
        if line.startswith("diff --git "):
            current = None
            in_hunk = False
            continue
        if not in_hunk:
            if line.startswith("+++ "):
                path = line[4:]
                if path == "/dev/null":
                    current = None
                else:
                    if path.startswith("b/"):
                        path = path[2:]
                    current = path
                    ranges.setdefault(path, [])
                continue
            if line.startswith("@@ "):
                in_hunk = True
        if line.startswith("@@ ") and current is not None:
            match = HUNK_RE.match(line)
            if match:
                start = int(match.group(1))
                count = int(match.group(2)) if match.group(2) is not None else 1
                if count > 0:
                    ranges[current].append((start, start + count - 1))
    return ranges


def load_version_macros():
    props = {}
    for line in (ROOT / "gradle.properties").read_text(encoding="utf-8").splitlines():
        text = line.strip()
        if not text or text.startswith("#") or "=" not in text:
            continue
        key, value = text.split("=", 1)
        props[key.strip()] = value.strip()
    settings = (ROOT / "settings.gradle").read_text(encoding="utf-8")
    match = re.search(r"def\s+preprocessorVersions\s*=\s*\[(.*?)\]", settings, re.S)
    if not match:
        raise LintError("could not parse preprocessorVersions from settings.gradle")
    versions = re.findall(r'"([^"]+)"', match.group(1))
    if not versions:
        raise LintError("preprocessorVersions list is empty in settings.gradle")
    mc_version = props.get("mcVer", "")
    if mc_version not in versions:
        mc_version = "26.4.1"
    if mc_version not in versions:
        raise LintError("MC version not found in preprocessorVersions: " + mc_version)
    macros = {}
    for index, version in enumerate(versions):
        macros["MC_" + version.replace(".", "_")] = index
    macros["MC_VER"] = versions.index(mc_version)
    macros["DEV_BUILD"] = "dev" in props.get("mod_version", "").lower()
    macros["INJECT_RENDER_DOC"] = props.get("enableRenderDocInjection", "").lower() == "true"
    return macros


class ConditionParser:
    def __init__(self, text, pos, macros):
        self.text = text
        self.pos = pos
        self.macros = macros

    def _next(self):
        match = TOKEN_RE.match(self.text, self.pos)
        if not match:
            return None
        self.pos = match.end()
        return match.group(1) or match.group(2) or match.group(3)

    def _peek(self):
        pos = self.pos
        token = self._next()
        self.pos = pos
        return token

    @staticmethod
    def _truth(value):
        return bool(value) if isinstance(value, bool) else value != 0

    def _operand(self):
        token = self._next()
        if token is None:
            raise LintError("missing operand in preprocessor condition")
        if token.isdigit():
            return int(token)
        if token in ("true", "false"):
            return token == "true"
        if not token.isidentifier():
            raise LintError("unexpected token in preprocessor condition: " + token)
        if token in self.macros:
            return self.macros[token]
        # Manifold treats undefined preprocessor symbols as false/0.
        return 0

    def _unary(self):
        token = self._peek()
        if token == "!":
            self._next()
            return not self._truth(self._unary())
        if token == "(":
            self._next()
            value = self._or()
            if self._next() != ")":
                raise LintError("missing closing parenthesis in preprocessor condition")
            return value
        return self._operand()

    def _cmp(self):
        left = self._unary()
        token = self._peek()
        if token not in ("==", "!=", "<", "<=", ">", ">="):
            return left
        self._next()
        right = self._unary()
        if token == "==":
            return left == right
        if token == "!=":
            return left != right
        a, b = int(left), int(right)
        if token == "<":
            return a < b
        if token == "<=":
            return a <= b
        if token == ">":
            return a > b
        return a >= b

    def _and(self):
        value = self._cmp()
        while self._peek() == "&&":
            self._next()
            right = self._cmp()
            value = self._truth(value) and self._truth(right)
        return value

    def _or(self):
        value = self._and()
        while self._peek() == "||":
            self._next()
            right = self._and()
            value = self._truth(value) or self._truth(right)
        return value

    def evaluate(self):
        value = self._or()
        return self._truth(value), self.pos


def preprocess_java(text, macros):
    output = []
    stack = []

    def active():
        return stack[-1][2] if stack else True

    for lineno, raw_line in enumerate(text.splitlines(keepends=True), 1):
        line = raw_line.rstrip("\r\n")
        ending = raw_line[len(line):]
        matches = list(DIRECTIVE_RE.finditer(line))
        if not matches:
            output.append(line if active() else "")
            output.append(ending)
            continue
        pieces = []
        pos = 0
        for match in matches:
            if match.start() < pos:
                continue
            if active():
                pieces.append(line[pos:match.start()])
            kind = match.group(1)
            if kind in ("if", "elif"):
                try:
                    value, end = ConditionParser(line, match.end(), macros).evaluate()
                except LintError as exc:
                    raise LintError("line %d: %s" % (lineno, exc))
                pos = end
                if kind == "if":
                    parent = active()
                    cond = parent and value
                    stack.append([parent, cond, cond])
                else:
                    if not stack:
                        raise LintError("line %d: #elif without #if" % lineno)
                    parent, taken, _ = stack[-1]
                    cond = parent and not taken and value
                    stack[-1] = [parent, taken or cond, cond]
            elif kind == "else":
                if not stack:
                    raise LintError("line %d: #else without #if" % lineno)
                parent, taken, _ = stack[-1]
                stack[-1] = [parent, True, parent and not taken]
                pos = match.end()
            else:
                if not stack:
                    raise LintError("line %d: #endif without #if" % lineno)
                stack.pop()
                pos = match.end()
        if active():
            pieces.append(line[pos:])
        output.append("".join(pieces))
        output.append(ending)
    if stack:
        raise LintError("unterminated preprocessor #if block")
    return "".join(output)


def find_java():
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        exe = "java.exe" if os.name == "nt" else "java"
        candidate = pathlib.Path(java_home) / "bin" / exe
        if candidate.is_file():
            return str(candidate)
    java = shutil.which("java")
    if java:
        return java
    raise LintError("java not found; set JAVA_HOME or add java to PATH")


def escape_command(text):
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def run_checkstyle(java_changes, macros):
    jar = os.environ.get("CHECKSTYLE_JAR")
    if not jar:
        raise LintError("CHECKSTYLE_JAR is not set (needed for changed Java files)")
    jar_path = pathlib.Path(jar)
    if not jar_path.is_file():
        raise LintError("CHECKSTYLE_JAR does not exist: " + jar)
    config = ROOT / "config/checkstyle.xml"
    if not config.is_file():
        raise LintError("missing Checkstyle config: " + str(config))
    java = find_java()
    findings = []
    with tempfile.TemporaryDirectory(prefix="rawvk-pr-java-") as tmp:
        tmp_path = pathlib.Path(tmp)
        rel_paths = []
        for rel in sorted(java_changes):
            src = ROOT / rel
            if not src.is_file():
                raise LintError("changed Java file not found in checkout: " + rel)
            try:
                sanitized = preprocess_java(src.read_text(encoding="utf-8"), macros)
            except LintError as exc:
                raise LintError("%s: %s" % (rel, exc))
            dest = tmp_path / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(sanitized.encode("utf-8"))
            rel_paths.append(rel)
        proc = subprocess.run(
            [java, "-jar", str(jar_path), "-c", str(config), "-f", "xml", *rel_paths],
            cwd=tmp_path,
            capture_output=True,
            text=True,
        )
        # Checkstyle exits with the number of violations (capped at 255),
        # so a non-zero exit is expected whenever there are findings.
        try:
            xml_root = ET.fromstring(proc.stdout)
        except ET.ParseError as exc:
            raise LintError(
                "Checkstyle failed (exit %d): %s\n%s"
                % (proc.returncode, exc, (proc.stderr or proc.stdout).strip()[-2000:])
            )
        for file_el in xml_root.findall("file"):
            name = file_el.get("name") or ""
            path = pathlib.Path(name)
            if not path.is_absolute():
                path = tmp_path / path
            try:
                rel = path.resolve().relative_to(tmp_path.resolve()).as_posix()
            except ValueError:
                continue
            ranges = java_changes.get(rel)
            if ranges is None:
                continue
            for err in file_el.findall("error"):
                try:
                    line = int(err.get("line") or 0)
                except ValueError:
                    line = 0
                if line != 0 and not any(start <= line <= end for start, end in ranges):
                    continue
                findings.append((
                    rel,
                    line,
                    err.get("column") or "1",
                    err.get("severity") or "error",
                    err.get("message") or "",
                    err.get("source") or "",
                ))
    return rel_paths, findings


def run_slang(changed_slang):
    base = ROOT / SHADER_DIR
    if not base.is_dir():
        raise LintError("shader directory not found: " + SHADER_DIR)
    entry_points = {p.relative_to(ROOT).as_posix() for p in base.glob("*.slang")}
    all_files = set()
    for pattern in ("*.slang", "*.slangh"):
        all_files.update(p.relative_to(ROOT).as_posix() for p in base.rglob(pattern))
    includes = {}
    for rel in sorted(all_files):
        src = ROOT / rel
        found = set()
        for line in src.read_text(encoding="utf-8").splitlines():
            match = INCLUDE_RE.match(line)
            if not match:
                continue
            target = (src.parent / match.group(1)).resolve()
            try:
                target_rel = target.relative_to(ROOT.resolve()).as_posix()
            except ValueError:
                continue
            if target_rel in all_files:
                found.add(target_rel)
        includes[rel] = found
    reverse = collections.defaultdict(set)
    for rel, found in includes.items():
        for target in found:
            reverse[target].add(rel)
    ignored = sorted(set(changed_slang) - all_files)
    for rel in ignored:
        print("PR lint: ignored Slang file outside %s: %s" % (SHADER_DIR, rel))
    changed = {rel for rel in changed_slang if rel in all_files}
    affected = set()
    seen = set(changed)
    stack = list(changed)
    while stack:
        rel = stack.pop()
        if rel in entry_points:
            affected.add(rel)
        for dependent in reverse.get(rel, ()):
            if dependent not in seen:
                seen.add(dependent)
                stack.append(dependent)
    if not affected:
        print("PR lint: %d changed Slang file(s), no affected shader entry points to compile" % len(changed_slang))
        return 0, []
    slangc = os.environ.get("SLANGC")
    if not slangc:
        raise LintError("SLANGC is not set (needed for changed Slang shaders)")
    if not os.path.isfile(slangc) or not os.access(slangc, os.X_OK):
        raise LintError("SLANGC is not executable: " + slangc)
    findings = []
    with tempfile.TemporaryDirectory(prefix="rawvk-pr-slang-") as tmp:
        for rel in sorted(affected):
            out = pathlib.Path(tmp) / (pathlib.Path(rel).stem + ".spv")
            proc = subprocess.run(
                [slangc, rel, *SLANG_FLAGS, "-o", str(out)],
                cwd=ROOT,
                capture_output=True,
                text=True,
            )
            if proc.returncode != 0 or not out.is_file():
                findings.append((rel, (proc.stdout + proc.stderr).strip()))
    return len(affected), findings


def main():
    base = os.environ.get("PR_BASE_SHA", "").strip()
    head = os.environ.get("PR_HEAD_SHA", "").strip()
    if not base or not head:
        print("PR lint: PR_BASE_SHA and PR_HEAD_SHA must be set", file=sys.stderr)
        return 1
    try:
        changed = changed_lines(base, head)
        java_changes = {
            rel: ranges for rel, ranges in changed.items()
            if rel.endswith(".java") and ranges
        }
        slang_changes = {
            rel for rel in changed if rel.endswith((".slang", ".slangh"))
        }
        if not java_changes and not slang_changes:
            print("PR lint: no changed Java or Slang files (%s..%s)" % (base[:9], head[:9]))
            return 0
        macros = load_version_macros() if java_changes else None
        checked_java = []
        java_findings = []
        if java_changes:
            checked_java, java_findings = run_checkstyle(java_changes, macros)
        checked_slang = 0
        slang_findings = []
        if slang_changes:
            checked_slang, slang_findings = run_slang(slang_changes)
        for rel, line, column, _severity, message, source in java_findings:
            label = source.rsplit(".", 1)[-1] if source else "checkstyle"
            if label.endswith("Check"):
                label = label[:-5]
            if line > 0:
                print("::error file=%s,line=%d,col=%s::%s [%s]" % (
                    rel, line, column, escape_command(message), label))
            print("%s:%d:%s: %s [%s]" % (rel, line, column, message, label))
        for rel, output in slang_findings:
            print("::error file=%s::slangc lint failed (warnings are errors); see job log" % rel)
            print("Shader lint failure: " + rel)
            if output:
                print(output)
        total = len(java_findings) + len(slang_findings)
        if total:
            print("PR lint: FAILED (%d issue(s); %d Java file(s) checked on changed lines, %d shader(s) compiled)"
                  % (total, len(checked_java), checked_slang))
            return 1
        print("PR lint: ok (%d Java file(s) checked on changed lines, %d shader(s) compiled)"
              % (len(checked_java), checked_slang))
        return 0
    except LintError as exc:
        print("PR lint: error: " + str(exc), file=sys.stderr)
        return 1
    except (OSError, UnicodeDecodeError, subprocess.SubprocessError) as exc:
        print("PR lint: error: " + str(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
