"""Atomic build/compile verification and unified diff formatting."""

from __future__ import annotations

import difflib
import os
import re
import shutil
import subprocess
from pathlib import Path

PROJECT_WIDE_TOOLS = ("mvn", "gradlew", "swift", "cargo", "go", "tsc")

_FILE_LINE_COLON_RE = re.compile(r"([A-Za-z0-9_./-]+\.[A-Za-z0-9]+):(\d+)(?::\d+)?")
_FILE_JAVA_BRACKET_RE = re.compile(r"([A-Za-z0-9_./-]+\.java):\[(\d+),\d+\]")
_PYTHON_TRACE_FILE_RE = re.compile(r'File\s+"([^"]+)",\s+line\s+(\d+)')


def detect_verify_command(project_root: Path, rel_path: str) -> list[str] | None:
    """Choose a fast compile check matching the project toolchain."""
    if (project_root / "pom.xml").is_file():
        return ["mvn", "-B", "--no-transfer-progress", "test-compile"]
    if (project_root / "gradlew").is_file():
        return ["./gradlew", "-q", "compileJava"]
    is_swift_project = (project_root / "Package.swift").is_file() or rel_path.endswith(".swift")
    if is_swift_project:
        if (project_root / "scripts" / "build.sh").is_file():
            return ["bash", "scripts/build.sh"]
        if (project_root / "Package.swift").is_file():
            return ["swift", "build"]
        return ["swiftc", "-typecheck", rel_path]
    if (project_root / "Cargo.toml").is_file():
        return ["cargo", "check", "--quiet"]
    if (project_root / "go.mod").is_file():
        return ["go", "build", "./..."]
    if (project_root / "tsconfig.json").is_file() and shutil.which("npx"):
        return ["npx", "--no-install", "tsc", "--noEmit"]
    if rel_path.endswith(".py"):
        return ["python3", "-m", "py_compile", rel_path]
    if rel_path.endswith(".sh"):
        return ["bash", "-n", rel_path]
    if rel_path.endswith(".json"):
        return ["python3", "-m", "json.tool", rel_path]
    return None


def is_project_wide_verify(verify_cmd: list[str] | None) -> bool:
    """Return True if verify_cmd runs a whole-project build rather than a single-file check."""
    if not verify_cmd:
        return False
    joined = " ".join(verify_cmd).lower()
    if "scripts/build.sh" in joined:
        return True
    if "swiftc" in joined:
        return False
    head = Path(verify_cmd[0]).name.lower()
    if head in PROJECT_WIDE_TOOLS:
        return True
    if head == "npx" and "tsc" in joined:
        return True
    return False


def _is_maven_boilerplate(line: str) -> bool:
    trimmed = line.strip()
    if trimmed in ("[ERROR]", "[INFO]", "[WARNING]"):
        return True
    without_tag = trimmed
    for tag in ("[ERROR]", "[INFO]", "[WARNING]"):
        if without_tag.startswith(tag):
            without_tag = without_tag[len(tag) :].strip()
            break
    if not without_tag or set(without_tag) <= {"-", "="}:
        return True
    boilerplate_markers = (
        "scanning for projects",
        "compilation error :",
        "compilation error:",
        "failed to execute goal",
        "-> [help",
        "to see the full stack trace",
        "re-run maven",
        "for more information",
    )
    lower = without_tag.lower()
    return any(marker in lower for marker in boilerplate_markers)


_STDLIB_TRACE_NOISE = (
    "/unittest/",
    "\\unittest\\",
    "/importlib/",
    "\\importlib\\",
    "<frozen ",
    "/site-packages/pytest",
    "\\_pytest\\",
    "/_pytest/",
)


def extract_top_errors(output: str, limit: int = 5) -> list[str]:
    """Return up to `limit` high-signal compiler error lines from build output."""
    raw_lines = [line.rstrip() for line in output.replace("\r\n", "\n").splitlines() if line.strip()]
    lines = [line for line in raw_lines if not _is_maven_boilerplate(line)]
    if not lines:
        lines = raw_lines
    if not lines:
        return ["Verification command failed with no output."]

    compiler_markers = (
        ".java:",
        ".swift:",
        ".rs:",
        ".go:",
        ".ts:",
        ".tsx:",
        ".sh:",
        ":[",
        "cannot find symbol",
        "error:",
    )
    root_exc_markers = (
        "syntaxerror",
        "indentationerror",
        "assertionerror",
        "nameerror",
        "typeerror",
        "attributeerror",
        "valueerror",
        "keyerror",
        "runtimeerror",
    )
    secondary_exc_markers = ("importerror", "modulenotfounderror")

    compiler_errs: list[str] = []
    root_excs: list[str] = []
    secondary_excs: list[str] = []
    trace_frames: list[str] = []
    test_headers: list[str] = []

    for line in lines:
        lower = line.lower()
        if _PYTHON_TRACE_FILE_RE.search(line):
            if not any(noise in lower for noise in _STDLIB_TRACE_NOISE):
                trace_frames.append(line)
            continue
        if lower.startswith(("fail:", "error:")):
            test_headers.append(line)
            continue
        if any(m in lower for m in root_exc_markers):
            root_excs.append(line)
            continue
        if any(m in lower for m in secondary_exc_markers):
            secondary_excs.append(line)
            continue
        is_compiler = (any(m in lower for m in compiler_markers) and "warning:" not in lower) or (
            line.strip().startswith(("symbol:", "location:")) and bool(compiler_errs)
        )
        if is_compiler:
            compiler_errs.append(line)

    ordered: list[str] = []
    seen: set[str] = set()

    def _push(items: list[str]) -> None:
        for item in items:
            if item not in seen and len(ordered) < limit:
                seen.add(item)
                ordered.append(item)

    if compiler_errs and not trace_frames and not root_excs:
        _push(compiler_errs)
    else:
        _push(root_excs)
        _push(trace_frames[-2:])
        _push(compiler_errs)
        _push(secondary_excs)
        _push(test_headers)

    if ordered:
        return ordered[:limit]

    tail: list[str] = []
    for line in lines:
        if "[error]" in line.lower() and line not in seen:
            seen.add(line)
            tail.append(line)
    if tail:
        return tail[:limit]
    return lines[-limit:]


def parse_error_location(errors: list[str], project_root: Path) -> tuple[str, int] | None:
    """Extract the first (rel_path, line_no) inside project_root from compiler/test errors."""
    root = project_root.resolve()
    for line in errors:
        candidates: list[tuple[str, str]] = []
        for regex in (_PYTHON_TRACE_FILE_RE, _FILE_JAVA_BRACKET_RE, _FILE_LINE_COLON_RE):
            for m in regex.finditer(line):
                candidates.append((m.group(1), m.group(2)))
        for raw_path, raw_ln in candidates:
            try:
                line_no = max(1, int(raw_ln))
            except ValueError:
                continue
            p = Path(raw_path)
            resolved = p.resolve() if p.is_absolute() else (root / p).resolve()
            if resolved.is_relative_to(root) and resolved.is_file():
                return resolved.relative_to(root).as_posix(), line_no
    return None


def verify_candidate(
    project_root: Path,
    target_path: Path,
    original_text: str | None,
    candidate_text: str,
    verify_cmd: list[str] | None,
) -> tuple[bool, list[str]]:
    """Temporarily write candidate_text, run verify_cmd, and always restore original_text (or unlink new file)."""
    if not verify_cmd:
        return True, []

    created_new = original_text is None
    existed = target_path.exists()
    orig_stat = target_path.stat() if (not created_new and existed) else None
    created_dirs: list[Path] = []
    if not target_path.parent.exists():
        # Track newly created parent directories only if creating a new file
        cur = target_path.parent
        missing: list[Path] = []
        while not cur.exists() and cur != cur.parent:
            missing.append(cur)
            cur = cur.parent
        target_path.parent.mkdir(parents=True, exist_ok=True)
        created_dirs = missing

    env: dict[str, str] | None = None
    cmd_args = list(verify_cmd)
    env_overrides: dict[str, str] = {}
    while cmd_args and "=" in cmd_args[0] and not cmd_args[0].startswith((".", "/", "-")):
        k, v = cmd_args[0].split("=", 1)
        if k.isidentifier():
            env_overrides[k] = v
            cmd_args.pop(0)
        else:
            break
    if env_overrides:
        env = dict(os.environ)
        env.update(env_overrides)

    target_path.write_text(candidate_text, encoding="utf-8")
    try:
        proc = subprocess.run(
            cmd_args,
            cwd=str(project_root),
            env=env,
            capture_output=True,
            text=True,
            timeout=180,
        )
        if proc.returncode == 0:
            return True, []
        combined = "\n".join(part for part in (proc.stdout, proc.stderr) if part)
        return False, extract_top_errors(combined, limit=5)
    except subprocess.TimeoutExpired:
        return False, ["Verification timed out after 180s."]
    finally:
        if created_new:
            if target_path.exists():
                target_path.unlink()
            for d in created_dirs:
                try:
                    d.rmdir()
                except OSError:
                    break
        elif orig_stat is not None:
            target_path.write_text(original_text, encoding="utf-8")
            os.utime(target_path, ns=(orig_stat.st_atime_ns, orig_stat.st_mtime_ns))


def format_unified_diff(rel_path: str, original_text: str, candidate_text: str) -> str:
    """Format a standard unified diff for review before applying."""
    orig_lines = original_text.replace("\r\n", "\n").splitlines(keepends=True)
    cand_lines = candidate_text.replace("\r\n", "\n").splitlines(keepends=True)
    diff = difflib.unified_diff(
        orig_lines,
        cand_lines,
        fromfile=f"a/{rel_path}",
        tofile=f"b/{rel_path}",
    )
    return "".join(diff)
