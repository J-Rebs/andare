"""Two-step raw-code editing, deterministic targeting, file creation, exact replace, and multi-repair."""

from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .index import (
    CHUNK_LINES,
    CHUNK_STEP,
    ChunkSummary,
    IndexedFile,
    build_or_load_index,
    extract_cues,
    extract_headers,
    format_cue_suffix,
)
from .locate import TargetWindow, _pick_chunk, _zoom_window, locate_target
from .ollama import (
    DEFAULT_LOCATOR_MODEL,
    DEFAULT_SCOUT_MODEL,
    ChatResult,
    OllamaClient,
    parse_json_relaxed,
    strip_thinking,
)
from .outline import extract_symbols
from .search import search_repo
from .verify import detect_verify_command, verify_candidate

ANCHOR_SCHEMA = {
    "type": "object",
    "properties": {
        "action": {"type": "string", "enum": ["INSERT_AFTER", "INSERT_BEFORE", "REPLACE_LINES"]},
        "startLine": {"type": "integer"},
        "endLine": {"type": "integer"},
    },
    "required": ["action", "startLine", "endLine"],
}

_LINE_PREFIX_RE = re.compile(r"^\s*(\d{1,5}): ?(.*)$")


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


def strip_line_number_prefixes(
    code: str,
    start_line: int | None = None,
    end_line: int | None = None,
) -> str:
    """Remove accidentally echoed `123: ` snippet prefixes without touching real code labels."""
    if not code:
        return code
    raw_lines = code.split("\n")
    non_empty_indices = [idx for idx, ln in enumerate(raw_lines) if ln.strip()]
    if not non_empty_indices:
        return code

    parsed: list[tuple[int, int, str]] = []
    for idx in non_empty_indices:
        m = _LINE_PREFIX_RE.match(raw_lines[idx])
        if not m:
            continue
        parsed.append((idx, int(m.group(1)), m.group(2)))

    if not parsed:
        return code

    should_strip = False
    if len(parsed) >= 2:
        # Check for strictly increasing line numbers across matched lines
        nums = [p[1] for p in parsed]
        strictly_inc = all(b > a for a, b in zip(nums, nums[1:]))
        in_window = True
        if start_line is not None and end_line is not None:
            in_window = all((start_line - 15) <= n <= (end_line + 15) for n in nums)
        if strictly_inc and (in_window or len(parsed) >= len(non_empty_indices) * 0.7):
            should_strip = True
    elif (
        len(parsed) == len(non_empty_indices)
        and start_line is not None
        and end_line is not None
        and all((start_line - 5) <= p[1] <= (end_line + 5) for p in parsed)
    ):
        should_strip = True

    if not should_strip:
        return code

    out_lines = list(raw_lines)
    for idx, _, remainder in parsed:
        out_lines[idx] = remainder
    return "\n".join(out_lines)


def extract_file_header(lines: list[str], max_lines: int = 25) -> str:
    """Extract compact package/imports/top-level declarations for context when editing deep in a file."""
    header_lines: list[str] = []
    for ln, raw in enumerate(lines[: max(1, max_lines * 2)], start=1):
        trimmed = raw.strip()
        if not trimmed:
            continue
        if trimmed.startswith(
            (
                "package ",
                "import ",
                "from ",
                "using ",
                "use ",
                "#include",
                "class ",
                "public class ",
                "final class ",
                "struct ",
                "public struct ",
                "enum ",
                "interface ",
                "protocol ",
                "actor ",
                "def ",
                "async def ",
                "export ",
                "const ",
                "type ",
            )
        ):
            header_lines.append(f"{ln:4d}: {raw}")
            if len(header_lines) >= max_lines:
                break
    return "\n".join(header_lines)


def _resolve_in_project(project_root: Path, rel_path: str) -> tuple[str, Path]:
    root = project_root.resolve()
    target = (root / rel_path).resolve()
    if not target.is_relative_to(root):
        raise ValueError(f"Path escapes project root: {rel_path}")
    if not target.is_file():
        raise FileNotFoundError(f"File not found: {rel_path}")
    return target.relative_to(root).as_posix(), target


def _single_file_index(rel_path: str, target_path: Path, lines: list[str]) -> IndexedFile:
    """Build deterministic chunk summaries for a single known file (0 scout LLM calls)."""
    total_lines = max(1, len(lines))
    chunks: list[ChunkSummary] = []
    start = 1
    while start <= total_lines:
        end = min(total_lines, start + CHUNK_LINES - 1)
        has_sw, cmds = extract_cues(lines, start, end)
        headers = extract_headers(lines, start, end, limit=4)
        header_txt = "; ".join(headers) if headers else f"Lines {start}-{end}"
        cue_suffix = format_cue_suffix(has_sw, cmds)
        chunks.append(ChunkSummary(start, end, f"{header_txt}{cue_suffix}"))
        if end >= total_lines:
            break
        start += CHUNK_STEP
    mtime_ms = int(target_path.stat().st_mtime * 1000)
    return IndexedFile(
        rel_path=rel_path,
        path=target_path,
        line_count=total_lines,
        mtime_ms=mtime_ms,
        file_summary=chunks[0].summary if chunks else rel_path,
        chunks=chunks,
    )


def resolve_target_window(
    project_root: Path,
    *,
    rel_path: str | None = None,
    symbol: str | None = None,
    start_line: int | None = None,
    end_line: int | None = None,
    search_query: str | None = None,
    task: str = "",
    indexed: list[IndexedFile] | None = None,
    client: OllamaClient | None = None,
    scout_model: str = DEFAULT_SCOUT_MODEL,
    locator_model: str = DEFAULT_LOCATOR_MODEL,
    trace: list[str] | None = None,
    log: Callable[[str], None] = print,
) -> TargetWindow:
    """Resolve an edit target window deterministically first, falling back to local LLM only if needed."""
    root = project_root.resolve()
    trace_buf = trace if trace is not None else []

    if rel_path:
        norm_rel, target_path = _resolve_in_project(root, rel_path)
        text = target_path.read_text(encoding="utf-8", errors="replace")
        lines, _ = _split_lines(text)
        total = max(1, len(lines))

        if symbol and symbol.strip():
            needle = symbol.strip()
            symbols = extract_symbols(lines, norm_rel)
            matches = [s for s in symbols if s.name == needle]
            if not matches:
                matches = [s for s in symbols if s.name.lower() == needle.lower()]
            if not matches:
                matches = [s for s in symbols if needle.lower() in s.name.lower()]
            if not matches:
                available = ", ".join(s.name for s in symbols[:15])
                hint = f" Available: {available}" if available else ""
                raise ValueError(f"Symbol '{needle}' not found in {norm_rel}.{hint}")
            chosen = matches[0]
            s = max(1, chosen.start_line)
            e = min(total, max(s, min(chosen.end_line + 1, chosen.start_line + 94)))
            return TargetWindow(norm_rel, target_path, s, e)

        if start_line is not None:
            s = max(1, min(int(start_line), total))
            req_end = int(end_line) if end_line is not None else (s + 74)
            e = min(total, max(s, req_end))
            return TargetWindow(norm_rel, target_path, s, e)

        if search_query and search_query.strip():
            sr = search_repo(root, search_query.strip(), path_prefix=norm_rel, max_matches=5, max_files=1)
            hits = sr.get("matchesByFile", {}).get(norm_rel) or []
            if not hits:
                raise ValueError(f"Search query '{search_query}' did not match in {norm_rel}.")
            hit_ln = int(hits[0][0])
            s = max(1, hit_ln - 25)
            e = min(total, s + 74)
            return TargetWindow(norm_rel, target_path, s, e)

        if total <= 120:
            return TargetWindow(norm_rel, target_path, 1, total)

        # Try matching any declared symbol mentioned in task text (0 LLM calls)
        if task.strip():
            symbols = extract_symbols(lines, norm_rel)
            task_tokens = set(re.findall(r"[A-Za-z_][A-Za-z0-9_]{2,}", task))
            sym_matches = [s for s in symbols if s.name in task_tokens]
            if not sym_matches:
                lowered_task = task.lower()
                sym_matches = [s for s in symbols if len(s.name) >= 4 and s.name.lower() in lowered_task]
            if sym_matches:
                # Prefer longest symbol name match
                chosen = max(sym_matches, key=lambda s: len(s.name))
                s = max(1, chosen.start_line - 4)
                e = min(total, max(s, min(chosen.end_line + 4, chosen.start_line + 94)))
                return TargetWindow(norm_rel, target_path, s, e)

        if client is None:
            return TargetWindow(norm_rel, target_path, 1, min(total, 95))

        file_item = _single_file_index(norm_rel, target_path, lines)
        c_start, c_end = _pick_chunk(task, file_item, client, locator_model, trace_buf, log)
        w_start, w_end = _zoom_window(task, file_item, c_start, c_end, client, locator_model, trace_buf, log)
        return TargetWindow(norm_rel, target_path, w_start, w_end)

    if client is None:
        raise ValueError("Specify rel_path (or provide an OllamaClient to locate automatically).")
    items = indexed if indexed is not None else build_or_load_index(root, client, scout_model, task=task, log=log)
    return locate_target(task, items, client, locator_model, trace_buf, log=log)


def _language_rules(rel_path: str) -> str:
    ext = Path(rel_path).suffix.lower()
    if ext == ".java":
        return (
            "- Match surrounding Java syntax (e.g. arrow switch `case \"/foo\" -> { ... }`).\n"
            "- If printing ASCII art, use short `out.println(\"...\")` calls rather than triple-quoted text blocks."
        )
    if ext == ".py":
        return "- Match surrounding Python indentation (4 spaces), type hints, and imports."
    if ext == ".swift":
        return "- Match surrounding Swift indentation, access control, and Swift concurrency/UI patterns."
    return "- Match surrounding language syntax, indentation, and conventions exactly."


def _format_user_context(
    lines: list[str],
    s: int,
    e: int,
    extra_context: str = "",
) -> str:
    parts: list[str] = []
    if s > 30:
        header = extract_file_header(lines, max_lines=20)
        if header:
            parts.append(f"File header/imports:\n{header}")
    if extra_context.strip():
        parts.append(f"Reference context:\n{extra_context.strip()}")
    parts.append(f"Target snippet (L{s}-L{e}):\n{_render_numbered(lines, s, e)}")
    return "\n\n".join(parts)


def pick_anchor(
    task: str,
    target: TargetWindow,
    lines: list[str],
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    log: Callable[[str], None] = print,
    *,
    extra_context: str = "",
    metrics: list[ChatResult] | None = None,
) -> EditAnchor:
    """Choose non-destructive anchor line + action via tiny GBNF JSON (no code in JSON)."""
    s = max(1, min(target.start_line, len(lines)))
    e = max(s, min(target.end_line, len(lines)))
    numbered = _render_numbered(lines, s, e)
    ctx_note = f"\n\nReference context:\n{extra_context.strip()}" if extra_context.strip() else ""

    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Pick where to apply ONE targeted edit in the numbered snippet.\n"
                    "- action:\n"
                    '  - "INSERT_AFTER": insert new code AFTER a single anchor line; deletes NO lines.\n'
                    '  - "INSERT_BEFORE": insert new code BEFORE a single anchor line; deletes NO lines.\n'
                    '  - "REPLACE_LINES": only when modifying or deleting existing lines startLine..endLine.\n'
                    "- For INSERT_AFTER / INSERT_BEFORE, set startLine == endLine to that SINGLE anchor line.\n"
                    "- To add behavior INSIDE an existing function/method, pick INSERT_AFTER a line inside its body (or REPLACE_LINES on its lines); NEVER pick INSERT_BEFORE the `def`/`func` signature line.\n"
                    "Output JSON only matching the schema."
                ),
            },
            {
                "role": "user",
                "content": f"Task: {task}\nFile: {target.rel_path} (L{s}-L{e}){ctx_note}\n\n{numbered}",
            },
        ],
        format_schema=ANCHOR_SCHEMA,
        max_tokens=64,
        temperature=0.0,
    )
    if metrics is not None:
        metrics.append(res)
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
    *,
    extra_context: str = "",
    max_tokens: int = 768,
    metrics: list[ChatResult] | None = None,
) -> str:
    """Generate plain fenced code (zero JSON string escaping)."""
    s = max(1, min(target.start_line, len(lines)))
    e = max(s, min(target.end_line, len(lines)))
    anchor_desc = _anchor_description(anchor, lines)
    context_body = _format_user_context(lines, s, e, extra_context=extra_context)

    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Output ONLY the exact code block inside a single ``` fence (no prose before or after).\n"
                    "Rules:\n"
                    "- NEVER include snippet line numbers (like ` 42: `) in your output.\n"
                    "- For INSERT_AFTER / INSERT_BEFORE: emit ONLY the NEW lines to insert with matching indentation; "
                    "do NOT repeat the anchor line or surrounding lines.\n"
                    "- For REPLACE_LINES: emit the complete updated replacement for lines "
                    f"L{anchor.start_line}-L{anchor.end_line} with matching indentation (preserving unchanged lines inside that range).\n"
                    "- Keep the edit self-contained using symbols/imports visible in the file header or reference context.\n"
                    + _language_rules(target.rel_path)
                ),
            },
            {
                "role": "user",
                "content": (
                    f"Task: {task}\nFile: {target.rel_path} (L{s}-L{e})\n"
                    f"Placement: {anchor_desc}\n\n{context_body}"
                ),
            },
        ],
        format_schema=None,
        max_tokens=max_tokens,
        temperature=0.1,
    )
    if metrics is not None:
        metrics.append(res)
    if res.prompt_tokens or res.output_tokens:
        log(f"[code: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Phase B3b: Code Block\n```text\n{res.content}\n```\n")
    extracted = extract_fenced_code(res.content)
    return strip_line_number_prefixes(extracted, s, e)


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
    *,
    extra_context: str = "",
    max_tokens: int = 768,
    metrics: list[ChatResult] | None = None,
) -> str:
    """Run one surgical repair pass given up to 5 real compiler error lines."""
    s = max(1, min(target.start_line, len(lines)))
    e = max(s, min(target.end_line, len(lines)))
    anchor_desc = _anchor_description(anchor, lines)
    err_block = "\n".join(errors[:5])
    context_body = _format_user_context(lines, s, e, extra_context=extra_context)

    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Rewrite the snippet to fix every error above and output ONLY the corrected code inside a single ``` fence.\n"
                    "NEVER include line numbers (like ` 42: `) in your output.\n"
                    "Emit ONLY the lines for the placement below, completely self-contained.\n"
                    + _language_rules(target.rel_path)
                ),
            },
            {
                "role": "user",
                "content": (
                    f"Task: {task}\nFile: {target.rel_path} (L{s}-L{e})\n"
                    f"Placement: {anchor_desc}\n\n"
                    f"Compiler/test errors:\n{err_block}\n\n"
                    f"Previous snippet:\n```\n{failed_code}\n```\n\n"
                    f"{context_body}"
                ),
            },
        ],
        format_schema=None,
        max_tokens=max_tokens,
        temperature=0.3,
    )
    if metrics is not None:
        metrics.append(res)
    if res.prompt_tokens or res.output_tokens:
        log(f"[repair: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Phase B4b: Repair Code\n```text\n{res.content}\n```\n")
    extracted = extract_fenced_code(res.content)
    return strip_line_number_prefixes(extracted, s, e)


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


def apply_exact_replace(source: str, find: str, replace: str, *, replace_all: bool = False) -> str:
    """Deterministically replace exact substring `find` with `replace` (zero LLM tokens)."""
    if not find:
        raise ValueError("'find' must be non-empty for exact replace.")
    count = source.count(find)
    if count == 0:
        raise ValueError("Exact 'find' text was not found in target file.")
    if count > 1 and not replace_all:
        raise ValueError(f"Exact 'find' text matched {count} times; pass replace_all=True or include more context.")
    if replace_all:
        return source.replace(find, replace)
    return source.replace(find, replace, 1)


def generate_new_file(
    task: str,
    rel_path: str,
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    *,
    extra_context: str = "",
    max_tokens: int = 2048,
    metrics: list[ChatResult] | None = None,
    log: Callable[[str], None] = print,
) -> str:
    """Generate a complete new file inside a single fenced block."""
    ctx_block = f"\n\nReference context:\n{extra_context.strip()}" if extra_context.strip() else ""
    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Create the complete contents of the requested new file inside a single ``` fence "
                    "(no prose before or after, no line numbers).\n"
                    + _language_rules(rel_path)
                ),
            },
            {
                "role": "user",
                "content": f"New file: {rel_path}\nTask: {task}{ctx_block}",
            },
        ],
        format_schema=None,
        max_tokens=max_tokens,
        temperature=0.1,
    )
    if metrics is not None:
        metrics.append(res)
    if res.prompt_tokens or res.output_tokens:
        log(f"[create: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Create File ({rel_path})\n```text\n{res.content}\n```\n")
    content = strip_line_number_prefixes(extract_fenced_code(res.content))
    return content + ("\n" if content and not content.endswith("\n") else "")


def repair_new_file(
    task: str,
    rel_path: str,
    failed_content: str,
    errors: list[str],
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    *,
    extra_context: str = "",
    max_tokens: int = 2048,
    metrics: list[ChatResult] | None = None,
    log: Callable[[str], None] = print,
) -> str:
    """Repair a newly generated file using up to 5 real compiler/test error lines."""
    err_block = "\n".join(errors[:5])
    ctx_block = f"\n\nReference context:\n{extra_context.strip()}" if extra_context.strip() else ""
    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Fix every error below and output ONLY the complete corrected file inside a single ``` fence "
                    "(no prose, no line numbers).\n"
                    + _language_rules(rel_path)
                ),
            },
            {
                "role": "user",
                "content": (
                    f"File: {rel_path}\nTask: {task}\n\n"
                    f"Errors:\n{err_block}\n\n"
                    f"Previous content:\n```\n{failed_content}\n```{ctx_block}"
                ),
            },
        ],
        format_schema=None,
        max_tokens=max_tokens,
        temperature=0.25,
    )
    if metrics is not None:
        metrics.append(res)
    if res.prompt_tokens or res.output_tokens:
        log(f"[repair-create: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Repair Created File ({rel_path})\n```text\n{res.content}\n```\n")
    content = strip_line_number_prefixes(extract_fenced_code(res.content))
    return content + ("\n" if content and not content.endswith("\n") else "")


def rewrite_file(
    task: str,
    target: TargetWindow,
    original: str,
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    *,
    extra_context: str = "",
    max_tokens: int = 2048,
    metrics: list[ChatResult] | None = None,
    log: Callable[[str], None] = print,
) -> str:
    """Rewrite a small file completely in one fenced-code pass."""
    ctx_block = f"\n\nReference context:\n{extra_context.strip()}" if extra_context.strip() else ""
    res = client.chat(
        coder_model,
        [
            {
                "role": "system",
                "content": (
                    "Output ONLY the complete updated file inside a single ``` fence "
                    "(no prose, no line numbers). Preserve unrelated functions and comments.\n"
                    + _language_rules(target.rel_path)
                ),
            },
            {
                "role": "user",
                "content": (
                    f"Task: {task}\nFile: {target.rel_path}{ctx_block}\n\n"
                    f"Current file:\n```\n{original}\n```"
                ),
            },
        ],
        format_schema=None,
        max_tokens=max_tokens,
        temperature=0.1,
    )
    if metrics is not None:
        metrics.append(res)
    if res.prompt_tokens or res.output_tokens:
        log(f"[rewrite: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")
    trace.append(f"## Rewrite File ({target.rel_path})\n```text\n{res.content}\n```\n")
    content = strip_line_number_prefixes(extract_fenced_code(res.content))
    had_nl = original.endswith("\n")
    if content and had_nl and not content.endswith("\n"):
        content += "\n"
    return content


def run_edit_with_repairs(
    project_root: Path,
    task: str,
    target: TargetWindow,
    original: str,
    client: OllamaClient,
    coder_model: str,
    trace: list[str],
    *,
    verify_cmd: list[str] | None = None,
    extra_context: str = "",
    max_repairs: int = 2,
    mode: str = "patch",
    metrics: list[ChatResult] | None = None,
    log: Callable[[str], None] = print,
) -> tuple[bool, str, list[str], int]:
    """Generate an edit (patch or rewrite), atomically verify, and run up to `max_repairs` repair loops."""
    lines, _ = _split_lines(original)
    effective_verify = verify_cmd
    if mode == "rewrite" or len(lines) <= 40 and mode == "auto":
        candidate = rewrite_file(
            task,
            target,
            original,
            client,
            coder_model,
            trace,
            extra_context=extra_context,
            metrics=metrics,
            log=log,
        )
        if not candidate.strip():
            return False, original, [f"Empty rewrite output for {target.rel_path}."], 0
        ok, errors = verify_candidate(project_root, target.path, original, candidate, effective_verify)
        repairs_used = 0
        while not ok and repairs_used < max(0, int(max_repairs)):
            repairs_used += 1
            repaired = repair_new_file(
                task,
                target.rel_path,
                candidate,
                errors,
                client,
                coder_model,
                trace,
                extra_context=extra_context,
                metrics=metrics,
                log=log,
            )
            if not repaired.strip():
                return False, candidate, errors, repairs_used
            candidate = repaired
            ok, errors = verify_candidate(project_root, target.path, original, candidate, effective_verify)
        return ok, candidate, errors, repairs_used

    if mode == "replace_window":
        s_w = max(1, min(target.start_line, max(1, len(lines))))
        e_w = max(s_w, min(target.end_line, max(1, len(lines))))
        anchor = EditAnchor("REPLACE_LINES", s_w, e_w)
    else:
        anchor = pick_anchor(
            task,
            target,
            lines,
            client,
            coder_model,
            trace,
            log=log,
            extra_context=extra_context,
            metrics=metrics,
        )
    code = generate_code(
        task,
        target,
        lines,
        anchor,
        client,
        coder_model,
        trace,
        log=log,
        extra_context=extra_context,
        metrics=metrics,
    )
    if not code.strip():
        return False, original, [f"Empty code output for {target.rel_path}."], 0

    candidate = apply_edit(original, anchor, code)
    ok, errors = verify_candidate(project_root, target.path, original, candidate, effective_verify)
    trace.append(f"## Verify Initial\nPassed: {ok}\n")

    repairs_used = 0
    last_code = code
    cur_target = target
    while not ok and repairs_used < max(0, int(max_repairs)):
        repairs_used += 1
        trace.append("Errors:\n- " + "\n- ".join(errors) + "\n")
        log(f"Verification failed ({errors[0]}) — running repair {repairs_used}/{max_repairs}...")
        # On 2nd+ repair, widen window by +/-15 lines for broader context
        if repairs_used >= 2:
            cur_target = TargetWindow(
                target.rel_path,
                target.path,
                max(1, target.start_line - 15),
                min(len(lines), target.end_line + 15),
            )
        repaired_code = repair_code(
            task,
            cur_target,
            lines,
            anchor,
            last_code,
            errors,
            client,
            coder_model,
            trace,
            log=log,
            extra_context=extra_context,
            metrics=metrics,
        )
        if not repaired_code.strip():
            return False, candidate, errors, repairs_used
        last_code = repaired_code
        candidate = apply_edit(original, anchor, repaired_code)
        ok, errors = verify_candidate(project_root, target.path, original, candidate, effective_verify)
        trace.append(f"## Verify After Repair {repairs_used}\nPassed: {ok}\n")

    if not ok:
        trace.append("Errors:\n- " + "\n- ".join(errors) + "\n")
    return ok, candidate, errors, repairs_used


def ensure_verify_command(
    project_root: Path,
    rel_path: str,
    verify_override: str | None = None,
    no_verify: bool = False,
) -> list[str] | None:
    """Resolve verification command for a file edit or creation."""
    if no_verify:
        return None
    if verify_override:
        import shlex

        return shlex.split(verify_override)
    return detect_verify_command(project_root, rel_path)
