"""Hierarchical enum-constrained location of directory, file, chunk, and sub-window."""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .index import IndexedFile, extract_cues, extract_headers, extract_method_names, format_cue_suffix
from .ollama import OllamaClient, enum_schema, parse_json_relaxed

SUB_WINDOW_LINES = 75
SUB_WINDOW_STEP = 50
ZOOM_THRESHOLD_LINES = 90


@dataclass(frozen=True)
class TargetWindow:
    rel_path: str
    path: Path
    start_line: int
    end_line: int


def _log_metrics(stage: str, prompt_tok: int, out_tok: int, tok_s: float, log: Callable[[str], None]) -> None:
    if prompt_tok or out_tok:
        log(f"[{stage}: prompt {prompt_tok} tok -> {out_tok} tok @ {tok_s:.1f} tok/s]")


def _match_enum(options: list[str], value: object) -> int:
    if isinstance(value, str) and value.strip():
        needle = value.strip().lower()
        for idx, opt in enumerate(options):
            if opt.lower() == needle:
                return idx
    return 0


def _group_by_dir(indexed: list[IndexedFile]) -> list[tuple[str, list[IndexedFile]]]:
    groups: dict[str, list[IndexedFile]] = {}
    for item in indexed:
        parent = Path(item.rel_path).parent.as_posix()
        groups.setdefault(parent if parent else ".", []).append(item)
    return list(groups.items())


def _pick_directory(
    task: str,
    indexed: list[IndexedFile],
    client: OllamaClient,
    locator_model: str,
    trace: list[str],
    log: Callable[[str], None],
) -> list[IndexedFile]:
    dirs = _group_by_dir(indexed)
    if len(dirs) <= 1 or len(indexed) <= 10:
        return indexed

    dir_names: list[str] = []
    bullets: list[str] = []
    for dname, group in dirs:
        dir_names.append(dname)
        names = ", ".join(Path(f.rel_path).name for f in group[:6])
        if len(group) > 6:
            names += f", +{len(group) - 6} more"
        cues = ""
        first_snippet = ""
        for f in group:
            bracket = f.file_summary.find("[")
            if bracket >= 0 and not cues:
                cues = " " + f.file_summary[bracket:]
            if not first_snippet:
                clean = (f.file_summary[:bracket] if bracket >= 0 else f.file_summary).strip()
                first_snippet = clean if len(clean) <= 120 else clean[:117] + "..."
        bullets.append(f"- {dname} ({len(group)} files: {names}){cues} — {first_snippet}")

    res = client.chat(
        locator_model,
        [
            {
                "role": "system",
                "content": (
                    "Pick the ONE directory whose existing code handles this kind of feature. "
                    "If the task adds a slash command (like `/foo`), prefer the directory tagged `[switch; commands: /...]`. "
                    "Output JSON only matching the schema."
                ),
            },
            {"role": "user", "content": f"Task: {task}\n\nDirectories:\n" + "\n".join(bullets)},
        ],
        format_schema=enum_schema("directory", dir_names),
        max_tokens=48,
        temperature=0.0,
    )
    _log_metrics("pick-dir", res.prompt_tokens, res.output_tokens, res.tok_per_sec, log)
    trace.append(f"## Phase B1a: Directory Picker\n```json\n{res.content}\n```\n")
    obj = parse_json_relaxed(res.content) or {}
    idx = _match_enum(dir_names, obj.get("directory"))
    return dirs[idx][1]


def _pick_file(
    task: str,
    candidates: list[IndexedFile],
    client: OllamaClient,
    locator_model: str,
    trace: list[str],
    log: Callable[[str], None],
) -> IndexedFile:
    if len(candidates) == 1:
        return candidates[0]
    paths = [f.rel_path for f in candidates]
    bullets = [f"- {f.rel_path} ({f.line_count}L): {f.file_summary}" for f in candidates]
    res = client.chat(
        locator_model,
        [
            {
                "role": "system",
                "content": (
                    "Pick the ONE targetFile whose summary and [switch; commands: ...] best match "
                    "where the coding task belongs. "
                    "If the task adds a slash command (like `/foo`), prefer the entry tagged with "
                    "`[switch; commands: /...]` over a plain `[switch]`. "
                    "Output JSON only matching the schema."
                ),
            },
            {"role": "user", "content": f"Task: {task}\n\nFiles:\n" + "\n".join(bullets)},
        ],
        format_schema=enum_schema("targetFile", paths),
        max_tokens=48,
        temperature=0.0,
    )
    _log_metrics("pick-file", res.prompt_tokens, res.output_tokens, res.tok_per_sec, log)
    trace.append(f"## Phase B1b: File Picker\n```json\n{res.content}\n```\n")
    obj = parse_json_relaxed(res.content) or {}
    return candidates[_match_enum(paths, obj.get("targetFile"))]


def _pick_chunk(
    task: str,
    file: IndexedFile,
    client: OllamaClient,
    locator_model: str,
    trace: list[str],
    log: Callable[[str], None],
) -> tuple[int, int]:
    if len(file.chunks) == 1:
        return file.chunks[0].start_line, file.chunks[0].end_line
    text = file.path.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines = lines[:-1]
    ranges = [f"L{c.start_line}-L{c.end_line}" for c in file.chunks]
    bullets = []
    for c in file.chunks:
        names = extract_method_names(lines, c.start_line, c.end_line, limit=8)
        summary = c.summary.strip()
        cue = ""
        if summary.endswith("]") and "[" in summary:
            idx = summary.rfind("[")
            cue = summary[idx:].strip()
            prose = summary[:idx].strip()
        else:
            prose = summary
        parts = [f"- L{c.start_line}-L{c.end_line}"]
        if cue:
            parts.append(cue)
        if names:
            parts.append(f"({', '.join(names)})")
        bullets.append(f"{' '.join(parts)}: {prose}")
    res = client.chat(
        locator_model,
        [
            {
                "role": "system",
                "content": (
                    "Pick the ONE chunkRange where the edit belongs. "
                    "If the task adds a slash command (like `/foo`), you MUST pick the chunk tagged "
                    "`[switch; commands: /...]` (not a bare `[switch]`). "
                    "Output JSON only matching the schema."
                ),
            },
            {
                "role": "user",
                "content": f"Task: {task}\nFile: {file.rel_path}\n\nChunks:\n" + "\n".join(bullets),
            },
        ],
        format_schema=enum_schema("chunkRange", ranges),
        max_tokens=48,
        temperature=0.0,
    )
    _log_metrics("pick-chunk", res.prompt_tokens, res.output_tokens, res.tok_per_sec, log)
    trace.append(f"## Phase B2a: Chunk Picker\n```json\n{res.content}\n```\n")
    obj = parse_json_relaxed(res.content) or {}
    picked = file.chunks[_match_enum(ranges, obj.get("chunkRange"))]
    return picked.start_line, picked.end_line


def _zoom_window(
    task: str,
    file: IndexedFile,
    w_start: int,
    w_end: int,
    client: OllamaClient,
    locator_model: str,
    trace: list[str],
    log: Callable[[str], None],
) -> tuple[int, int]:
    if (w_end - w_start + 1) <= ZOOM_THRESHOLD_LINES:
        return w_start, w_end

    text = file.path.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines = lines[:-1]
    w_start = max(1, w_start)
    w_end = min(len(lines), w_end)

    windows: list[tuple[int, int, str]] = []
    start = w_start
    while start <= w_end:
        end = min(w_end, start + SUB_WINDOW_LINES - 1)
        eff_start = start
        if end == w_end and (end - eff_start + 1) < SUB_WINDOW_LINES:
            eff_start = max(w_start, end - SUB_WINDOW_LINES + 1)
        label = f"L{eff_start}-L{end}"
        if not windows or windows[-1][2] != label:
            windows.append((eff_start, end, label))
        if end >= w_end:
            break
        start += SUB_WINDOW_STEP

    if len(windows) <= 1:
        return w_start, w_end

    sub_ranges = [w[2] for w in windows]
    bullets: list[str] = []
    for s, e, label in windows:
        has_sw, cmds = extract_cues(lines, s, e)
        headers = extract_headers(lines, s, e, limit=4)
        header_text = "; ".join(headers) if headers else "(code block)"
        cue_suffix = format_cue_suffix(has_sw, cmds, max_commands=8)
        bullets.append(f"- {label}: {header_text}{cue_suffix}")

    res = client.chat(
        locator_model,
        [
            {
                "role": "system",
                "content": (
                    "Pick the ONE chunkRange whose method headers and [switch; commands: ...] contain the COMPLETE "
                    "target method/switch for the task (prefer the window with the most matching commands). "
                    "Output JSON only matching the schema."
                ),
            },
            {
                "role": "user",
                "content": (
                    f"Task: {task}\nFile: {file.rel_path}\n"
                    f"Sub-windows: {', '.join(sub_ranges)}\n\n" + "\n".join(bullets)
                ),
            },
        ],
        format_schema=enum_schema("chunkRange", sub_ranges),
        max_tokens=48,
        temperature=0.0,
    )
    _log_metrics("zoom-window", res.prompt_tokens, res.output_tokens, res.tok_per_sec, log)
    trace.append(f"## Phase B2b: Sub-Window Zoom\n```json\n{res.content}\n```\n")
    obj = parse_json_relaxed(res.content) or {}
    picked = windows[_match_enum(sub_ranges, obj.get("chunkRange"))]
    return picked[0], picked[1]


def locate_target(
    task: str,
    indexed: list[IndexedFile],
    client: OllamaClient,
    locator_model: str,
    trace: list[str],
    log: Callable[[str], None] = print,
) -> TargetWindow:
    """Narrow down from directory -> file -> chunk -> <=75-line sub-window via GBNF enums."""
    if not indexed:
        raise RuntimeError("No source files discovered in project.")
    dir_files = _pick_directory(task, indexed, client, locator_model, trace, log)
    chosen_file = _pick_file(task, dir_files, client, locator_model, trace, log)
    log(f"  Target file: {chosen_file.rel_path}")
    chunk_start, chunk_end = _pick_chunk(task, chosen_file, client, locator_model, trace, log)
    win_start, win_end = _zoom_window(
        task, chosen_file, chunk_start, chunk_end, client, locator_model, trace, log
    )
    log(f"  Selected window: {chosen_file.rel_path} L{win_start}-L{win_end}")
    trace.append(
        "Target JSON:\n```json\n"
        + json.dumps(
            {"relPath": chosen_file.rel_path, "startLine": win_start, "endLine": win_end},
            indent=2,
        )
        + "\n```\n"
    )
    return TargetWindow(chosen_file.rel_path, chosen_file.path, win_start, win_end)
