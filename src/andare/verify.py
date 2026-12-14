"""Atomic build/compile verification and unified diff formatting."""

from __future__ import annotations

import difflib
import subprocess
from pathlib import Path


def detect_verify_command(project_root: Path, rel_path: str) -> list[str] | None:
    """Choose a fast compile check matching the project toolchain."""
    if (project_root / "pom.xml").is_file():
        return ["mvn", "-q", "test-compile"]
    if (project_root / "gradlew").is_file():
        return ["./gradlew", "-q", "compileJava"]
    if rel_path.endswith(".py"):
        return ["python3", "-m", "py_compile", rel_path]
    return None


def extract_top_errors(output: str, limit: int = 5) -> list[str]:
    """Return up to `limit` high-signal compiler error lines from build output."""
    lines = [line.rstrip() for line in output.replace("\r\n", "\n").splitlines() if line.strip()]
    if not lines:
        return ["Verification command failed with no output."]

    prioritized: list[str] = []
    seen: set[str] = set()
    for line in lines:
        lower = line.lower()
        is_compiler_err = (
            "[error]" in lower
            and (".java:" in lower or "error:" in lower or "cannot find symbol" in lower)
        ) or (
            "error:" in lower or "syntaxerror" in lower or "indentationerror" in lower
        ) or (
            line.strip().startswith(("symbol:", "location:")) and prioritized
        )
        if is_compiler_err and line not in seen:
            seen.add(line)
            prioritized.append(line)
            if len(prioritized) >= limit:
                return prioritized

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
