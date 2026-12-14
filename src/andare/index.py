"""Lazy disk-backed progressive compaction and deterministic cue extraction."""

from __future__ import annotations

import os
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .ollama import OllamaClient, parse_json_relaxed

CHUNK_LINES = 200
CHUNK_STEP = 180
MAX_FILES = 200

IGNORED_DIRS = {
    ".git",
    "target",
    "build",
    "dist",
    "node_modules",
    ".venv",
    "__pycache__",
    ".andare",
    ".idea",
    ".vscode",
    "ecco-chats",
}

SUPPORTED_EXTS = {
    ".java",
    ".py",
    ".ts",
    ".tsx",
    ".js",
    ".jsx",
    ".go",
    ".rs",
    ".kt",
    ".swift",
    ".sh",
    ".rb",
    ".c",
    ".h",
    ".cpp",
}

SLASH_CMD_RE = re.compile(r'"(/[a-zA-Z0-9_-]+)"')

SUMMARY_SCHEMA = {
    "type": "object",
    "properties": {"summary": {"type": "string"}},
    "required": ["summary"],
}

CONTROL_PREFIXES = (
    "if ",
    "if(",
    "for ",
    "for(",
    "while ",
    "while(",
    "switch ",
    "switch(",
    "catch ",
    "catch(",
    "try ",
    "try{",
    "try:",
    "else",
    "elif ",
    "elif(",
    "return ",
    "new ",
    "case ",
    "default:",
    "default ->",
)


@dataclass(frozen=True)
class ChunkSummary:
    start_line: int
    end_line: int
    summary: str


@dataclass(frozen=True)
class IndexedFile:
    rel_path: str
    path: Path
    line_count: int
    mtime_ms: int
    file_summary: str
    chunks: list[ChunkSummary]


def extract_cues(lines: list[str], start_line: int, end_line: int) -> tuple[bool, list[str]]:
    """Extract switch/match presence and quoted slash-command literals from a 1-based range."""
    has_switch = False
    commands: list[str] = []
    seen: set[str] = set()
    lo = max(1, start_line)
    hi = min(len(lines), end_line)
    for ln in range(lo, hi + 1):
        line = lines[ln - 1]
        if "switch (" in line or "switch(" in line or "match " in line or line.lstrip().startswith("switch "):
            has_switch = True
        for cmd in SLASH_CMD_RE.findall(line):
            if cmd not in seen:
                seen.add(cmd)
                commands.append(cmd)
    return has_switch, commands


def format_cue_suffix(has_switch: bool, commands: list[str], max_commands: int = 8) -> str:
    """Format compact cue tag suffix for directory, file, chunk, and window prompts."""
    parts: list[str] = []
    if has_switch:
        parts.append("switch")
    if commands:
        parts.append("commands: " + ", ".join(commands[:max_commands]))
    return f" [{'; '.join(parts)}]" if parts else ""


DECL_NAME_RE = re.compile(r"([A-Za-z_$][A-Za-z0-9_$]*)$")
CONTROL_WORDS = {"if", "for", "while", "switch", "catch", "try", "else", "return", "new", "synchronized"}
DECL_MODIFIERS = (
    "public ",
    "private ",
    "protected ",
    "internal ",
    "fileprivate ",
    "open ",
    "static ",
    "final ",
    "synchronized ",
    "abstract ",
    "default ",
    "mutating ",
    "override ",
    "nonisolated ",
    "void ",
    "func ",
    "fn ",
    "function ",
    "async ",
    "export ",
)


def _is_declaration_line(trimmed: str) -> bool:
    if "(" not in trimmed or trimmed.startswith(("}", "//", "*")) or trimmed.startswith(CONTROL_PREFIXES):
        return False
    if trimmed.startswith(("def ", "async def ")) and trimmed.endswith(":"):
        return True
    if trimmed.endswith("{") and (
        trimmed.startswith(("func ", "init("))
        or (trimmed.startswith(DECL_MODIFIERS) and (" func " in trimmed or " init(" in trimmed))
    ):
        return True
    return trimmed.endswith("{") and "->" not in trimmed and "=" not in trimmed and trimmed.startswith(DECL_MODIFIERS)


def extract_headers(lines: list[str], start_line: int, end_line: int, limit: int = 4) -> list[str]:
    """Extract up to `limit` declaration/method headers from a 1-based inclusive line range."""
    headers: list[str] = []
    lo = max(1, start_line)
    hi = min(len(lines), end_line)
    for ln in range(lo, hi + 1):
        trimmed = lines[ln - 1].strip()
        if not _is_declaration_line(trimmed):
            continue
        snippet = trimmed if len(trimmed) <= 60 else trimmed[:57] + "..."
        headers.append(snippet)
        if len(headers) >= limit:
            break
    return headers


def extract_method_names(lines: list[str], start_line: int, end_line: int, limit: int = 10) -> list[str]:
    """Extract up to `limit` unique bare method/function names from a 1-based line range."""
    names: list[str] = []
    seen: set[str] = set()
    lo = max(1, start_line)
    hi = min(len(lines), end_line)
    for ln in range(lo, hi + 1):
        trimmed = lines[ln - 1].strip()
        if not _is_declaration_line(trimmed):
            continue
        before_paren = trimmed.split("(", 1)[0].rstrip()
        before_paren = re.sub(r"<[^>]*>$", "", before_paren).rstrip()
        match = DECL_NAME_RE.search(before_paren)
        if not match:
            continue
        name = match.group(1)
        if name in CONTROL_WORDS or name in seen:
            continue
        seen.add(name)
        names.append(name)
        if len(names) >= limit:
            break
    return names


def safe_name(name: str) -> str:
    return re.sub(r"[^a-zA-Z0-9._-]", "_", name or "project")


def default_cache_base() -> Path:
    return Path.home() / ".andare" / "v2"


def project_cache_dir(project_root: Path, cache_base: Path | None = None) -> Path:
    base = cache_base if cache_base is not None else default_cache_base()
    return base / safe_name(project_root.resolve().name)


def _toc_path(cache_dir: Path, rel_path: str) -> Path:
    return cache_dir / "chunks" / f"{safe_name(rel_path)}.toc.txt"


def _discover_files(project_root: Path, task: str) -> list[tuple[str, Path, int]]:
    include_tests = "test" in (task or "").lower()
    discovered: list[tuple[str, Path, int]] = []
    for dirpath, dirnames, filenames in os.walk(project_root):
        dirnames[:] = sorted(
            d for d in dirnames if d not in IGNORED_DIRS and not d.startswith(".")
        )
        for fname in sorted(filenames):
            fpath = Path(dirpath) / fname
            if fpath.suffix.lower() not in SUPPORTED_EXTS:
                continue
            rel = fpath.relative_to(project_root).as_posix()
            is_test_path = (
                rel.startswith(("src/test/", "Tests/"))
                or "/src/test/" in rel
                or "/Tests/" in rel
                or any(part.endswith("Tests") for part in Path(rel).parts[:-1])
            )
            if not include_tests and is_test_path:
                continue
            try:
                mtime_ms = fpath.stat().st_mtime_ns // 1_000_000
            except OSError:
                continue
            discovered.append((rel, fpath, mtime_ms))
            if len(discovered) >= MAX_FILES:
                return _sort_discovered(discovered)
    return _sort_discovered(discovered)


def _sort_discovered(items: list[tuple[str, Path, int]]) -> list[tuple[str, Path, int]]:
    return sorted(items, key=lambda x: (0 if x[0].startswith(("src/main/", "Sources/")) else 1, x[0]))


def _try_load_cached(
    toc_file: Path, rel_path: str, fpath: Path, expected_mtime_ms: int
) -> IndexedFile | None:
    if not toc_file.is_file():
        return None
    try:
        text = toc_file.read_text(encoding="utf-8")
    except OSError:
        return None

    mtime_ms: int | None = None
    file_summary = ""
    line_count = 0
    chunks: list[ChunkSummary] = []
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("# mtime="):
            try:
                mtime_ms = int(line[len("# mtime=") :].strip())
            except ValueError:
                return None
        elif line.startswith("# lines="):
            try:
                line_count = int(line[len("# lines=") :].strip())
            except ValueError:
                pass
        elif line.startswith("# summary="):
            file_summary = line[len("# summary=") :].strip()
        elif line.startswith("L") and ":" in line:
            range_part, sum_part = line[1:].split(":", 1)
            if "-L" in range_part:
                s_str, e_str = range_part.split("-L", 1)
                try:
                    chunks.append(ChunkSummary(int(s_str.strip()), int(e_str.strip()), sum_part.strip()))
                except ValueError:
                    continue
    if mtime_ms != expected_mtime_ms or not file_summary or not chunks:
        return None
    if line_count <= 0:
        line_count = chunks[-1].end_line
    return IndexedFile(
        rel_path=rel_path,
        path=fpath,
        line_count=line_count,
        mtime_ms=mtime_ms,
        file_summary=file_summary,
        chunks=chunks,
    )


def _write_toc(toc_file: Path, item: IndexedFile) -> None:
    toc_file.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        f"# mtime={item.mtime_ms}",
        f"# lines={item.line_count}",
        f"# summary={item.file_summary}",
    ]
    for ch in item.chunks:
        lines.append(f"L{ch.start_line}-L{ch.end_line}: {ch.summary}")
    toc_file.write_text("\n".join(lines) + "\n", encoding="utf-8")


def _write_repo_index(cache_dir: Path, items: list[IndexedFile]) -> None:
    cache_dir.mkdir(parents=True, exist_ok=True)
    lines = [f"{it.rel_path} ({it.line_count}L): {it.file_summary}" for it in items]
    (cache_dir / "repo-index.txt").write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")


def _summarize_text(
    client: OllamaClient, scout_model: str, system_prompt: str, user_prompt: str, fallback: str
) -> str:
    res = client.chat(
        scout_model,
        [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
        format_schema=SUMMARY_SCHEMA,
        max_tokens=64,
        temperature=0.1,
    )
    obj = parse_json_relaxed(res.content)
    if obj and isinstance(obj.get("summary"), str) and obj["summary"].strip():
        return " ".join(obj["summary"].strip().split())
    return fallback


def _index_stale_file(
    rel_path: str,
    fpath: Path,
    mtime_ms: int,
    client: OllamaClient,
    scout_model: str,
) -> IndexedFile:
    text = fpath.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines = lines[:-1]
    total_lines = max(1, len(lines))

    chunks: list[ChunkSummary] = []
    all_cmds: list[str] = []
    seen_cmds: set[str] = set()
    any_switch = False

    start = 1
    while start <= total_lines:
        end = min(total_lines, start + CHUNK_LINES - 1)
        numbered = "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(start, end + 1))
        has_sw, cmds = extract_cues(lines, start, end)
        any_switch = any_switch or has_sw
        for c in cmds:
            if c not in seen_cmds:
                seen_cmds.add(c)
                all_cmds.append(c)

        cue_hint = format_cue_suffix(has_sw, cmds)
        raw_summary = _summarize_text(
            client,
            scout_model,
            "Summarize what this code chunk does in ONE short sentence naming key classes, methods, or handlers.",
            f"File: {rel_path} (L{start}-L{end})\n\n{numbered}",
            f"Lines {start}-{end} of {Path(rel_path).name}",
        )
        chunk_summary = f"{raw_summary}{cue_hint}" if cue_hint and cue_hint not in raw_summary else raw_summary
        chunks.append(ChunkSummary(start, end, chunk_summary))
        if end >= total_lines:
            break
        start += CHUNK_STEP

    if len(chunks) == 1:
        file_summary = chunks[0].summary
    else:
        bullet_list = "\n".join(f"- L{c.start_line}-L{c.end_line}: {c.summary}" for c in chunks)
        rollup = _summarize_text(
            client,
            scout_model,
            "Summarize the whole file in ONE short sentence from these chunk summaries.",
            f"File: {rel_path} ({total_lines}L)\n{bullet_list}",
            chunks[0].summary,
        )
        suffix = format_cue_suffix(any_switch, all_cmds)
        file_summary = f"{rollup}{suffix}" if suffix and suffix not in rollup else rollup

    return IndexedFile(
        rel_path=rel_path,
        path=fpath,
        line_count=total_lines,
        mtime_ms=mtime_ms,
        file_summary=file_summary,
        chunks=chunks,
    )


def build_or_load_index(
    project_root: Path,
    client: OllamaClient,
    scout_model: str,
    task: str = "",
    cache_base: Path | None = None,
    log: Callable[[str], None] = print,
) -> list[IndexedFile]:
    """Lazily compact stale files with scout_model, skipping unchanged files by mtime."""
    root = project_root.resolve()
    cache_dir = project_cache_dir(root, cache_base)
    discovered = _discover_files(root, task)
    indexed: list[IndexedFile] = []
    stale: list[tuple[str, Path, int]] = []

    for rel, fpath, mtime_ms in discovered:
        cached = _try_load_cached(_toc_path(cache_dir, rel), rel, fpath, mtime_ms)
        if cached is not None:
            indexed.append(cached)
        else:
            stale.append((rel, fpath, mtime_ms))

    if not stale:
        log(f"Phase A [CACHE HIT]: all {len(indexed)} files cached (0 scout calls).")
        _write_repo_index(cache_dir, indexed)
        return indexed

    log(f"Phase A [INDEX]: summarizing {len(stale)}/{len(discovered)} stale files ({scout_model})...")
    for idx, (rel, fpath, mtime_ms) in enumerate(stale, start=1):
        item = _index_stale_file(rel, fpath, mtime_ms, client, scout_model)
        _write_toc(_toc_path(cache_dir, rel), item)
        indexed.append(item)
        if idx % 10 == 0 or idx == len(stale):
            log(f"  indexed {idx}/{len(stale)} files")

    by_rel = {it.rel_path: it for it in indexed}
    ordered = [by_rel[rel] for rel, _, _ in discovered if rel in by_rel]
    _write_repo_index(cache_dir, ordered)
    return ordered
