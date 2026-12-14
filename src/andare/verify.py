"""Atomic build/compile verification and unified diff formatting."""

from __future__ import annotations

import difflib
import os
import subprocess
from pathlib import Path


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
    if rel_path.endswith(".py"):
        return ["python3", "-m", "py_compile", rel_path]
    return None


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


def extract_top_errors(output: str, limit: int = 5) -> list[str]:
    """Return up to `limit` high-signal compiler error lines from build output."""
    raw_lines = [line.rstrip() for line in output.replace("\r\n", "\n").splitlines() if line.strip()]
    lines = [line for line in raw_lines if not _is_maven_boilerplate(line)]
    if not lines:
        lines = raw_lines
    if not lines:
        return ["Verification command failed with no output."]

    prioritized: list[str] = []
    seen: set[str] = set()
    for line in lines:
        lower = line.lower()
        is_compiler_err = (
            (
                ".java:" in lower
                or ":[" in lower
                or "cannot find symbol" in lower
                or "error:" in lower
                or "syntaxerror" in lower
                or "indentationerror" in lower
            )
            and "warning:" not in lower
        ) or (
            line.strip().startswith(("symbol:", "location:")) and prioritized
        )
        if is_compiler_err and line not in seen:
            seen.add(line)
            prioritized.append(line)
            if len(prioritized) >= limit:
                return prioritized
    if prioritized:
        return prioritized[:limit]

    tail: list[str] = []
    for line in lines:
        if "[error]" in line.lower() and line not in seen:
            seen.add(line)
            tail.append(line)
    if tail:
        return tail[:limit]
    return lines[-limit:]


def verify_candidate(
    project_root: Path,
    target_path: Path,
    original_text: str,
    candidate_text: str,
    verify_cmd: list[str] | None,
) -> tuple[bool, list[str]]:
    """Temporarily write candidate_text, run verify_cmd, and always restore original_text."""
    if not verify_cmd:
        return True, []

    orig_stat = target_path.stat()
    target_path.write_text(candidate_text, encoding="utf-8")
    try:
        proc = subprocess.run(
            verify_cmd,
            cwd=str(project_root),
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
