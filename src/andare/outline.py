"""Deterministic zero-LLM repository outline and targeted symbol reader."""

from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .index import DECL_NAME_RE, _discover_files, _is_declaration_line

TYPE_DECL_RE = re.compile(
    r"^(?:@[A-Za-z_][A-Za-z0-9_]*(?:\([^)]*\))?\s+)*"
    r"(?:(?:public|private|protected|internal|fileprivate|open|final|abstract|static|export|default|pub|data|sealed)\s+)*"
    r"(class|struct|enum|interface|protocol|actor|extension|trait|record)\s+"
    r"([A-Za-z_$][A-Za-z0-9_$]*)"
)

CONTROL_NAMES = {"if", "for", "while", "switch", "catch", "try", "else", "return", "new", "synchronized"}


@dataclass(frozen=True)
class SymbolEntry:
    name: str
    kind: str
    start_line: int
    end_line: int
    signature: str


def _scan_brace_block_end(lines: list[str], start_line: int) -> int:
    """Find matching closing brace for a block starting at 1-based start_line."""
    depth = 0
    saw_open = False
    n = len(lines)
    for ln in range(start_line, n + 1):
        line = lines[ln - 1]
        i = 0
        length = len(line)
        in_str: str | None = None
        escaped = False
        while i < length:
            ch = line[i]
            if escaped:
                escaped = False
                i += 1
                continue
            if in_str is not None:
                if ch == "\\":
                    escaped = True
                elif ch == in_str:
                    in_str = None
                i += 1
                continue
            if ch == "/" and i + 1 < length and line[i + 1] == "/":
                break
            if ch in ('"', "'"):
                in_str = ch
                i += 1
                continue
            if ch == "{":
                depth += 1
                saw_open = True
            elif ch == "}" and saw_open:
                depth -= 1
                if depth <= 0:
                    return ln
            i += 1
    return min(n, start_line + 120)


def _scan_python_block_end(lines: list[str], start_line: int) -> int:
    """Find end line of an indented Python class/def block."""
    start_raw = lines[start_line - 1]
    start_indent = len(start_raw) - len(start_raw.lstrip(" \t"))
    last_nonblank = start_line
    for ln in range(start_line + 1, len(lines) + 1):
        raw = lines[ln - 1]
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            if stripped:
                last_nonblank = ln
            continue
        indent = len(raw) - len(raw.lstrip(" \t"))
        if indent <= start_indent:
            return last_nonblank
        last_nonblank = ln
    return last_nonblank


def _compute_end_line(lines: list[str], start_line: int, rel_path: str) -> int:
    trimmed = lines[start_line - 1].strip()
    if rel_path.endswith(".py") or trimmed.endswith(":"):
        return _scan_python_block_end(lines, start_line)
    if "{" in lines[start_line - 1]:
        return _scan_brace_block_end(lines, start_line)
    return start_line


def _extract_func_name(trimmed: str) -> str | None:
    before_paren = trimmed.split("(", 1)[0].rstrip()
    before_paren = re.sub(r"<[^>]*>$", "", before_paren).rstrip()
    match = DECL_NAME_RE.search(before_paren)
    if not match:
        return None
    name = match.group(1)
    return None if name in CONTROL_NAMES else name


def extract_symbols(lines: list[str], rel_path: str = "") -> list[SymbolEntry]:
    """Extract type and function/method declarations with accurate 1-based line ranges."""
    entries: list[SymbolEntry] = []
    for ln, raw in enumerate(lines, start=1):
        trimmed = raw.strip()
        if not trimmed or trimmed.startswith(("//", "#", "*", "}")):
            continue

        type_match = TYPE_DECL_RE.match(trimmed)
        if type_match and (trimmed.endswith("{") or trimmed.endswith(":")):
            kind, name = type_match.group(1), type_match.group(2)
            end_ln = _compute_end_line(lines, ln, rel_path)
            sig = trimmed if len(trimmed) <= 72 else trimmed[:69] + "..."
            entries.append(SymbolEntry(name=name, kind=kind, start_line=ln, end_line=end_ln, signature=sig))
            continue

        if _is_declaration_line(trimmed):
            name = _extract_func_name(trimmed)
            if not name:
                continue
            kind = "func" if ("func " in trimmed or trimmed.startswith(("def ", "async def ", "fn ", "function "))) else "method"
            end_ln = _compute_end_line(lines, ln, rel_path)
            sig = trimmed if len(trimmed) <= 72 else trimmed[:69] + "..."
            entries.append(SymbolEntry(name=name, kind=kind, start_line=ln, end_line=end_ln, signature=sig))
    return entries


def build_repo_outline(
    project_root: Path,
    *,
    path_prefix: str = "",
    include_tests: bool = True,
    max_symbols_per_file: int = 25,
) -> dict[str, Any]:
    """Build a dense zero-LLM skeleton map of files and top declarations across a repository."""
    root = project_root.resolve()
    discovered = _discover_files(root, task="test" if include_tests else "")
    prefix = path_prefix.strip().strip("/")
    if prefix:
        prefix_slash = prefix + "/"
        discovered = [
            item for item in discovered if item[0] == prefix or item[0].startswith(prefix_slash)
        ]

    sections: list[str] = []
    total_lines = 0
    for rel_path, fpath, _ in discovered:
        text = fpath.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
        lines = text.split("\n")
        if lines and lines[-1] == "":
            lines = lines[:-1]
        line_count = len(lines)
        total_lines += line_count
        symbols = extract_symbols(lines, rel_path)

        block = [f"{rel_path} ({line_count}L)"]
        for sym in symbols[:max_symbols_per_file]:
            block.append(f"  {sym.kind} {sym.name} [L{sym.start_line}-L{sym.end_line}]")
        if len(symbols) > max_symbols_per_file:
            block.append(f"  ... (+{len(symbols) - max_symbols_per_file} more)")
        sections.append("\n".join(block))

    return {
        "fileCount": len(discovered),
        "totalLines": total_lines,
        "outline": "\n".join(sections),
    }


def read_symbol(
    project_root: Path,
    rel_path: str,
    *,
    symbol: str = "",
    start_line: int | None = None,
    end_line: int | None = None,
    context_lines: int = 2,
    max_lines: int = 120,
) -> dict[str, Any]:
    """Read only a named symbol or compact line range from a repository file."""
    root = project_root.resolve()
    target = (root / rel_path).resolve()
    if not target.is_relative_to(root):
        raise ValueError(f"Path escapes project root: {rel_path}")
    if not target.is_file():
        raise ValueError(f"File not found: {rel_path}")

    text = target.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines = lines[:-1]
    total_lines = len(lines)
    norm_rel = target.relative_to(root).as_posix()

    max_lines = max(1, int(max_lines))
    context_lines = max(0, int(context_lines))

    if start_line is not None:
        s = max(1, min(int(start_line), max(1, total_lines)))
        req_end = int(end_line) if end_line is not None else (s + max_lines - 1)
        e = min(total_lines, max(s, req_end))
        truncated = False
        if (e - s + 1) > max_lines:
            e = s + max_lines - 1
            truncated = True
        code = "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(s, e + 1))
        return {
            "relPath": norm_rel,
            "symbol": symbol or f"L{s}-L{e}",
            "kind": "range",
            "startLine": s,
            "endLine": e,
            "totalLines": total_lines,
            "truncated": truncated,
            "otherMatches": [],
            "code": code,
        }

    needle = symbol.strip()
    if not needle:
        raise ValueError("Provide either 'symbol' or 'startLine'.")

    symbols = extract_symbols(lines, norm_rel)
    matches = [s for s in symbols if s.name == needle]
    if not matches:
        lower = needle.lower()
        matches = [s for s in symbols if s.name.lower() == lower]
    if not matches:
        lower = needle.lower()
        matches = [s for s in symbols if lower in s.name.lower()]

    if not matches:
        available = ", ".join(s.name for s in symbols[:15])
        hint = f" Available: {available}" if available else " (no named declarations detected)"
        raise ValueError(f"Symbol '{needle}' not found in {norm_rel}.{hint}")

    chosen = matches[0]
    others = [f"{m.kind} {m.name} [L{m.start_line}-L{m.end_line}]" for m in matches[1:]]
    s = max(1, chosen.start_line - context_lines)
    e = min(total_lines, chosen.end_line + context_lines)
    truncated = False
    if (e - s + 1) > max_lines:
        e = s + max_lines - 1
        truncated = True

    code = "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(s, e + 1))
    return {
        "relPath": norm_rel,
        "symbol": chosen.name,
        "kind": chosen.kind,
        "startLine": s,
        "endLine": e,
        "totalLines": total_lines,
        "truncated": truncated,
        "otherMatches": others,
        "code": code,
    }


def read_symbols_batch(
    project_root: Path,
    reads: list[dict[str, Any]],
    *,
    default_context_lines: int = 2,
    default_max_lines: int = 120,
) -> list[dict[str, Any]]:
    """Read multiple named symbols or line ranges in a single deterministic batch."""
    if not reads:
        raise ValueError("Provide a non-empty 'reads' list.")
    items: list[dict[str, Any]] = []
    for entry in reads:
        if not isinstance(entry, dict) or not entry.get("relPath"):
            raise ValueError("Each item in 'reads' must include 'relPath'.")
        start_val = entry.get("startLine")
        end_val = entry.get("endLine")
        ctx_val = entry.get("contextLines")
        max_val = entry.get("maxLines")
        items.append(
            read_symbol(
                project_root,
                str(entry["relPath"]),
                symbol=str(entry.get("symbol") or ""),
                start_line=int(start_val) if start_val is not None else None,
                end_line=int(end_val) if end_val is not None else None,
                context_lines=int(ctx_val) if ctx_val is not None else default_context_lines,
                max_lines=int(max_val) if max_val is not None else default_max_lines,
            )
        )
    return items
