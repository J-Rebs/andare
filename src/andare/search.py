"""Deterministic zero-LLM repository search grouped by file."""

from __future__ import annotations

import re
import shutil
import subprocess
from pathlib import Path
from typing import Any

from .index import _discover_files

EXCLUDED_GLOBS = [
    "!.git/**",
    "!node_modules/**",
    "!.build/**",
    "!dist/**",
    "!target/**",
    "!__pycache__/**",
    "!runtime-cache/**",
    "!.venv/**",
    "!ecco-chats/**",
]

LINE_CLIP_CHARS = 160


def _clip_line(text: str, limit: int = LINE_CLIP_CHARS) -> str:
    stripped = text.rstrip("\r\n")
    if len(stripped) <= limit:
        return stripped
    return stripped[: limit - 3] + "..."


def _resolve_search_scope(root: Path, path_prefix: str) -> tuple[Path, str]:
    prefix = path_prefix.strip().strip("/")
    if not prefix:
        return root, ""
    candidate = (root / prefix).resolve()
    if not candidate.is_relative_to(root):
        raise ValueError(f"pathPrefix escapes project root: {path_prefix}")
    return candidate, candidate.relative_to(root).as_posix()


def _search_with_rg(
    rg_bin: str,
    root: Path,
    scope: Path,
    query: str,
    *,
    regex: bool,
    case_sensitive: bool,
) -> list[tuple[str, int, str]] | None:
    cmd = [
        rg_bin,
        "--no-heading",
        "--with-filename",
        "--line-number",
        "--color=never",
        "--no-messages",
    ]
    if not regex:
        cmd.append("-F")
    if not case_sensitive:
        cmd.append("-i")
    for glob in EXCLUDED_GLOBS:
        cmd.extend(["-g", glob])
    cmd.extend(["--", query, str(scope)])

    try:
        proc = subprocess.run(cmd, cwd=str(root), capture_output=True, text=True, errors="replace", timeout=30)
    except Exception:
        return None

    # rg returns 0 (matches), 1 (no matches), 2 (error)
    if proc.returncode not in (0, 1):
        return None

    hits: list[tuple[str, int, str]] = []
    for raw in proc.stdout.splitlines():
        parts = raw.split(":", 2)
        if len(parts) != 3:
            continue
        file_str, line_str, line_text = parts
        try:
            line_no = int(line_str)
        except ValueError:
            continue
        fpath = Path(file_str)
        if not fpath.is_absolute():
            fpath = (root / fpath).resolve()
        else:
            fpath = fpath.resolve()
        try:
            rel_path = fpath.relative_to(root).as_posix()
        except ValueError:
            rel_path = file_str
        hits.append((rel_path, line_no, line_text))
    return hits


def _search_python_fallback(
    root: Path,
    prefix: str,
    query: str,
    *,
    regex: bool,
    case_sensitive: bool,
) -> list[tuple[str, int, str]]:
    flags = 0 if case_sensitive else re.IGNORECASE
    pattern = re.compile(query if regex else re.escape(query), flags)

    discovered = _discover_files(root, task="test")
    if prefix:
        prefix_slash = prefix + "/"
        discovered = [
            item for item in discovered if item[0] == prefix or item[0].startswith(prefix_slash)
        ]

    hits: list[tuple[str, int, str]] = []
    for rel_path, fpath, _ in discovered:
        text = fpath.read_text(encoding="utf-8", errors="replace")
        for ln, raw_line in enumerate(text.splitlines(), start=1):
            if pattern.search(raw_line):
                hits.append((rel_path, ln, raw_line))
    return hits


def search_repo(
    project_root: Path,
    query: str,
    *,
    path_prefix: str = "",
    regex: bool = False,
    case_sensitive: bool = False,
    max_matches: int = 40,
    max_files: int = 15,
) -> dict[str, Any]:
    """Deterministically search a repository, returning bounded matches grouped by file."""
    root = project_root.resolve()
    if not root.is_dir():
        raise ValueError(f"Project directory does not exist: {project_root}")

    needle = str(query or "")
    if not needle.strip():
        raise ValueError("Provide a non-empty search 'query'.")

    scope, norm_prefix = _resolve_search_scope(root, path_prefix)
    max_matches = max(1, int(max_matches))
    max_files = max(1, int(max_files))

    if not scope.exists():
        return {
            "query": needle,
            "pathPrefix": norm_prefix,
            "totalMatches": 0,
            "returnedMatches": 0,
            "filesMatched": 0,
            "truncated": False,
            "matchesByFile": {},
        }

    # Validate regex syntax eagerly even if rg is available
    if regex:
        try:
            re.compile(needle, 0 if case_sensitive else re.IGNORECASE)
        except re.error as exc:
            raise ValueError(f"Invalid regex '{needle}': {exc}") from exc

    rg_bin = shutil.which("rg")
    hits: list[tuple[str, int, str]] | None = None
    if rg_bin:
        hits = _search_with_rg(
            rg_bin,
            root,
            scope,
            needle,
            regex=regex,
            case_sensitive=case_sensitive,
        )
    if hits is None:
        hits = _search_python_fallback(
            root,
            norm_prefix,
            needle,
            regex=regex,
            case_sensitive=case_sensitive,
        )

    matches_by_file: dict[str, list[tuple[int, str]]] = {}
    returned_matches = 0
    matched_files_all: set[str] = set()
    truncated = False

    for rel_path, line_no, line_text in hits:
        matched_files_all.add(rel_path)
        if rel_path not in matches_by_file:
            if len(matches_by_file) >= max_files:
                truncated = True
                continue
            matches_by_file[rel_path] = []
        if returned_matches >= max_matches:
            truncated = True
            continue
        matches_by_file[rel_path].append((line_no, _clip_line(line_text)))
        returned_matches += 1

    # Remove any file key created just before max_matches was hit if it stayed empty
    matches_by_file = {k: v for k, v in matches_by_file.items() if v}

    return {
        "query": needle,
        "pathPrefix": norm_prefix,
        "totalMatches": len(hits),
        "returnedMatches": returned_matches,
        "filesMatched": len(matched_files_all),
        "truncated": truncated,
        "matchesByFile": matches_by_file,
    }
