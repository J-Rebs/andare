"""Two-step raw-code editing: GBNF JSON anchor + plain fenced code block."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable

from .locate import TargetWindow
from .ollama import OllamaClient, parse_json_relaxed, strip_thinking

ANCHOR_SCHEMA = {
    "type": "object",
    "properties": {
        "action": {"type": "string", "enum": ["INSERT_AFTER", "INSERT_BEFORE", "REPLACE_LINES"]},
        "startLine": {"type": "integer"},
        "endLine": {"type": "integer"},
    },
    "required": ["action", "startLine", "endLine"],
}


@dataclass(frozen=True)
class EditAnchor:
    action: str
    start_line: int
    end_line: int


def _split_lines(source: str) -> tuple[list[str], bool]:
    normalized = source.replace("\r\n", "\n")
    had_trailing_nl = normalized.endswith("\n")
    if not normalized:
        return [], False
    body = normalized[:-1] if had_trailing_nl else normalized
    return body.split("\n"), had_trailing_nl


def _render_numbered(lines: list[str], start_line: int, end_line: int) -> str:
    lo = max(1, start_line)
    hi = min(len(lines), end_line)
    return "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(lo, hi + 1))


def extract_fenced_code(raw: str) -> str:
    """Iteratively extract the first markdown code fence without touching indentation."""
    cleaned = strip_thinking(raw).replace("\r\n", "\n")
    if not cleaned:
        return ""
    fence_start = cleaned.find("```")
    if fence_start < 0:
        out = cleaned
        if out.startswith("\n"):
            out = out[1:]
        if out.endswith("\n"):
            out = out[:-1]
        return out

    newline_after_open = cleaned.find("\n", fence_start + 3)
    body_start = (newline_after_open + 1) if newline_after_open >= 0 else (fence_start + 3)
    fence_end = cleaned.find("```", body_start)
    body = cleaned[body_start:fence_end] if fence_end >= 0 else cleaned[body_start:]
    if body.endswith("\n"):
        body = body[:-1]
    return body


def pick_anchor(
    task: str,
    target: TargetWindow,
    lines: list[str],
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    log: Callable[[str], None] = print,
) -> EditAnchor:
    """Choose non-destructive anchor line + action via tiny GBNF JSON (no code in JSON)."""
    s = max(1, min(target.start_line, len(lines)))
    e = max(s, min(target.end_line, len(lines)))
    numbered = _render_numbered(lines, s, e)

    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Pick where to apply ONE targeted edit in the numbered snippet.\n"
                    "- action:\n"
                    '  - "INSERT_AFTER": insert new code AFTER a single anchor line (e.g. `switch (command) {` or an existing `case` line); deletes NO lines.\n'
                    '  - "INSERT_BEFORE": insert new code BEFORE a single anchor line (e.g. `default ->` or `}`); deletes NO lines.\n'
                    '  - "REPLACE_LINES": only when modifying or deleting existing lines startLine..endLine.\n'
                    "- For INSERT_AFTER / INSERT_BEFORE, set startLine == endLine to that SINGLE anchor line.\n"
                    "Output JSON only matching the schema."
                ),
            },
            {
                "role": "user",
                "content": f"Task: {task}\nFile: {target.rel_path} (L{s}-L{e})\n\n{numbered}",
            },
        ],
        format_schema=ANCHOR_SCHEMA,
        max_tokens=64,
        temperature=0.0,
    )
    if res.prompt_tokens or res.output_tokens:
        log(f"[anchor: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Phase B3a: Edit Anchor\n```json\n{res.content}\n```\n")

    obj = parse_json_relaxed(res.content) or {}
    raw_action = str(obj.get("action") or "INSERT_AFTER").strip().upper()
    action = raw_action if raw_action in ("INSERT_AFTER", "INSERT_BEFORE", "REPLACE_LINES") else "REPLACE_LINES"
    try:
        start_ln = int(obj.get("startLine", s))
    except (TypeError, ValueError):
        start_ln = s
    try:
        end_ln = int(obj.get("endLine", start_ln))
    except (TypeError, ValueError):
        end_ln = start_ln

    start_ln = max(s, min(start_ln, e))
    if action in ("INSERT_AFTER", "INSERT_BEFORE"):
        end_ln = start_ln
    else:
        end_ln = max(start_ln, min(end_ln, e))
    return EditAnchor(action, start_ln, end_ln)


def _anchor_description(anchor: EditAnchor, lines: list[str]) -> str:
    anchor_text = lines[anchor.start_line - 1]
    if anchor.action == "INSERT_AFTER":
        return f"INSERT_AFTER line {anchor.start_line}: {anchor_text.strip()}"
    if anchor.action == "INSERT_BEFORE":
        return f"INSERT_BEFORE line {anchor.start_line}: {anchor_text.strip()}"
    return f"REPLACE_LINES L{anchor.start_line}-L{anchor.end_line}"


def generate_code(
    task: str,
    target: TargetWindow,
    lines: list[str],
    anchor: EditAnchor,
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    log: Callable[[str], None] = print,
) -> str:
    """Generate plain fenced code (zero JSON string escaping)."""
    s = max(1, min(target.start_line, len(lines)))
    e = max(s, min(target.end_line, len(lines)))
    numbered = _render_numbered(lines, s, e)
    anchor_desc = _anchor_description(anchor, lines)

    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Output ONLY the exact code block inside a single ``` fence (no prose before or after).\n"
                    "Rules:\n"
                    "- For INSERT_AFTER / INSERT_BEFORE: emit ONLY the NEW lines to insert with matching indentation; "
                    "do NOT repeat the anchor line or surrounding lines.\n"
                    "- Keep the edit completely self-contained: use existing fields/streams visible in the snippet "
                    "(e.g. `out.println(...)` directly) and standard library calls; NEVER call undefined helper methods.\n"
                    "- Match surrounding syntax exactly (e.g. inside an arrow switch, use `case \"/foo\" -> { ... }`).\n"
                    '- If drawing ASCII art, use 3-6 short out.println("...") lines (<= 32 chars wide) '
                    "with plain printable ASCII (* + - = / | ^ o ( )); NEVER put raw backslashes "
                    "(like \\ ) inside strings or text blocks (avoid backslashes completely or escape as \\\\)."
                ),
            },
            {
                "role": "user",
                "content": (
                    f"Task: {task}\nFile: {target.rel_path} (L{s}-L{e})\n"
                    f"Placement: {anchor_desc}\n\n{numbered}"
                ),
            },
        ],
        format_schema=None,
        max_tokens=512,
        temperature=0.1,
    )
    if res.prompt_tokens or res.output_tokens:
        log(f"[code: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Phase B3b: Code Block\n```text\n{res.content}\n```\n")
    return extract_fenced_code(res.content)


def repair_code(
    task: str,
    target: TargetWindow,
    lines: list[str],
    anchor: EditAnchor,
    failed_code: str,
    errors: list[str],
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    log: Callable[[str], None] = print,
) -> str:
    """Run one surgical repair pass given up to 5 real compiler error lines."""
    s = max(1, min(target.start_line, len(lines)))
    e = max(s, min(target.end_line, len(lines)))
    numbered = _render_numbered(lines, s, e)
    anchor_desc = _anchor_description(anchor, lines)
    err_block = "\n".join(errors[:5])

    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Fix the compiler error(s) and output ONLY the corrected code inside a single ``` fence.\n"
                    "Emit ONLY the new lines for the placement below, completely self-contained, without calling undefined methods.\n"
                    "If javac reports 'illegal escape character', remove backslashes from ASCII art strings or escape them as \\\\."
                ),
            },
            {
                "role": "user",
                "content": (
                    f"Task: {task}\nFile: {target.rel_path} (L{s}-L{e})\n"
                    f"Placement: {anchor_desc}\n\n"
                    f"Compiler errors:\n{err_block}\n\n"
                    f"Previous snippet:\n```\n{failed_code}\n```\n\n"
                    f"Surrounding file window:\n{numbered}"
                ),
            },
        ],
        format_schema=None,
        max_tokens=512,
        temperature=0.1,
    )
    if res.prompt_tokens or res.output_tokens:
        log(f"[repair: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Phase B4b: Repair Code\n```text\n{res.content}\n```\n")
    return extract_fenced_code(res.content)


def apply_edit(source: str, anchor: EditAnchor, code: str) -> str:
    """Splice generated raw code into source at anchor without destroying indentation."""
    lines, had_trailing_nl = _split_lines(source)
    if not lines:
        return code

    code_norm = code.replace("\r\n", "\n")
    if code_norm.startswith("\n"):
        code_norm = code_norm[1:]
    if code_norm.endswith("\n"):
        code_norm = code_norm[:-1]
    code_lines = code_norm.split("\n")

    start = max(1, min(anchor.start_line, len(lines)))
    end = max(start, min(anchor.end_line, len(lines)))
    anchor_trim = lines[start - 1].strip()

    if anchor.action == "INSERT_AFTER":
        if len(anchor_trim) >= 4:
            for i, cl in enumerate(code_lines):
                if cl.strip():
                    if cl.strip() == anchor_trim:
                        code_lines = code_lines[i + 1 :]
                    break
        out_lines = lines[:start] + code_lines + lines[start:]
    elif anchor.action == "INSERT_BEFORE":
        if len(anchor_trim) >= 4:
            for i in range(len(code_lines) - 1, -1, -1):
                if code_lines[i].strip():
                    if code_lines[i].strip() == anchor_trim:
                        code_lines = code_lines[:i]
                    break
        out_lines = lines[: start - 1] + code_lines + lines[start - 1 :]
    else:
        out_lines = lines[: start - 1] + code_lines + lines[end:]

    joined = "\n".join(out_lines)
    return joined + ("\n" if had_trailing_nl and out_lines else "")
