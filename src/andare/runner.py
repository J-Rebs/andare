"""Pre-filtered local command execution keeping verbose stdout/stderr out of remote context."""

from __future__ import annotations

import re
import subprocess
import time
from datetime import datetime
from pathlib import Path
from typing import Any

from .index import safe_name
from .ollama import DEFAULT_SCOUT_MODEL, OllamaClient
from .summarize import summarize_text
from .verify import extract_top_errors

SIGNAL_RE = re.compile(
    r"(?:tests run:|ran \d+ test|all \d+ tests passed|\[pass\]|\[fail\]|\bpassed\b|\bfailed\b|"
    r"build success|build failure|bundled\s+|created:|error:|fatal:|warning:\s*.*error|\bok\s*$)",
    re.IGNORECASE,
)


def default_logs_dir() -> Path:
    return Path.home() / ".andare" / "logs"


def extract_signal_lines(output: str, exit_code: int, limit: int = 15) -> list[str]:
    """Extract high-signal pass/fail/test/error lines deterministically from verbose command output."""
    highlights: list[str] = []
    seen: set[str] = set()

    def _add(line: str) -> None:
        cleaned = line.rstrip()
        if not cleaned or cleaned in seen or len(highlights) >= limit:
            return
        seen.add(cleaned)
        highlights.append(cleaned)

    if exit_code != 0:
        for err in extract_top_errors(output, limit=min(limit, 10)):
            _add(err)

    for raw in output.replace("\r\n", "\n").splitlines():
        if SIGNAL_RE.search(raw):
            _add(raw.strip())
            if len(highlights) >= limit:
                break

    if not highlights:
        non_empty = [ln.rstrip() for ln in output.replace("\r\n", "\n").splitlines() if ln.strip()]
        for ln in non_empty[-min(limit, 12) :]:
            _add(ln)

    return highlights


def run_filtered_command(
    cwd: Path,
    command: str,
    *,
    focus: str = "",
    timeout_sec: int = 120,
    inline_max_lines: int = 40,
    inline_max_chars: int = 2500,
    use_llm: bool = False,
    client: OllamaClient | None = None,
    model: str = DEFAULT_SCOUT_MODEL,
    logs_dir: Path | None = None,
) -> dict[str, Any]:
    """Run a shell command in cwd and return compact filtered output (storing full output to disk when verbose)."""
    root = cwd.resolve()
    if not root.is_dir():
        raise ValueError(f"Working directory does not exist: {cwd}")
    if not command or not command.strip():
        raise ValueError("Provide a non-empty 'command'.")

    t0 = time.monotonic()
    try:
        proc = subprocess.run(
            command,
            shell=True,
            cwd=str(root),
            capture_output=True,
            text=True,
            errors="replace",
            timeout=max(1, int(timeout_sec)),
        )
    except subprocess.TimeoutExpired as exc:
        elapsed = round(time.monotonic() - t0, 2)
        out_part = exc.stdout.decode("utf-8", errors="replace") if isinstance(exc.stdout, bytes) else (exc.stdout or "")
        err_part = exc.stderr.decode("utf-8", errors="replace") if isinstance(exc.stderr, bytes) else (exc.stderr or "")
        combined = "\n".join(p for p in (out_part, err_part) if p)
        return {
            "exitCode": 124,
            "durationSec": elapsed,
            "rawLines": len(combined.splitlines()),
            "rawChars": len(combined),
            "filtered": True,
            "highlights": [f"Command timed out after {timeout_sec}s."] + extract_signal_lines(combined, 124, limit=8),
            "tail": [],
            "logPath": None,
        }

    elapsed = round(time.monotonic() - t0, 2)
    combined = "\n".join(part.rstrip("\n") for part in (proc.stdout, proc.stderr) if part).replace("\r\n", "\n")
    lines = combined.splitlines()
    raw_lines = len(lines)
    raw_chars = len(combined)

    if raw_lines <= inline_max_lines and raw_chars <= inline_max_chars:
        return {
            "exitCode": proc.returncode,
            "durationSec": elapsed,
            "rawLines": raw_lines,
            "rawChars": raw_chars,
            "filtered": False,
            "output": combined.strip(),
            "logPath": None,
        }

    target_dir = logs_dir if logs_dir is not None else default_logs_dir()
    target_dir.mkdir(parents=True, exist_ok=True)
    ts = datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    first_word = command.strip().split()[0]
    slug = safe_name(Path(first_word).name or "cmd")[:32]
    log_path = target_dir / f"{ts}-{slug}.log"
    log_path.write_text(combined + ("\n" if combined and not combined.endswith("\n") else ""), encoding="utf-8")

    highlights = extract_signal_lines(combined, proc.returncode, limit=15)
    highlight_set = set(highlights)
    non_empty = [ln.rstrip() for ln in lines if ln.strip()]
    tail = [ln for ln in non_empty[-12:] if ln not in highlight_set][-8:]

    result: dict[str, Any] = {
        "exitCode": proc.returncode,
        "durationSec": elapsed,
        "rawLines": raw_lines,
        "rawChars": raw_chars,
        "filtered": True,
        "highlights": highlights,
        "tail": tail,
        "logPath": str(log_path),
    }

    if use_llm and client is not None:
        try:
            result["llmSummary"] = summarize_text(combined, client, model=model, focus=focus)
        except Exception:
            pass

    return result
