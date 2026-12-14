"""Stdlib-only JSON-RPC 2.0 MCP stdio server for delegating tasks to Andare."""

from __future__ import annotations

import json
import shlex
import sys
from pathlib import Path
from typing import Any, Callable

from . import __version__
from .edit import apply_edit, generate_code, pick_anchor, repair_code
from .index import build_or_load_index, project_cache_dir
from .locate import locate_target
from .ollama import DEFAULT_CODER_MODEL, DEFAULT_LOCATOR_MODEL, DEFAULT_SCOUT_MODEL, OllamaClient
from .outline import build_repo_outline, read_symbol, read_symbols_batch
from .runner import run_filtered_command
from .search import search_repo
from .summarize import summarize_text
from .verify import detect_verify_command, format_unified_diff, verify_candidate

DETERMINISTIC_TOOL_DEFINITIONS: list[dict[str, Any]] = [
    {
        "name": "andare_outline",
        "description": "Deterministically map files, types, and function/method line ranges across a repository with zero LLM calls (~50ms).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "project": {"type": "string", "description": "Absolute path to target repository root"},
                "pathPrefix": {"type": "string", "description": "Optional directory prefix filter (e.g. 'Sources/EccoCore')"},
                "includeTests": {"type": "boolean", "description": "Include test directories (default true)"},
                "maxSymbolsPerFile": {"type": "integer", "description": "Max declarations shown per file (default 25)"},
            },
            "required": ["project"],
        },
    },
    {
        "name": "andare_read_symbol",
        "description": "Read a named symbol, line range, or batch (`reads: [...]`) deterministically with zero LLM tokens.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "project": {"type": "string", "description": "Absolute path to target repository root"},
                "relPath": {"type": "string", "description": "Relative path from project root (for single read)"},
                "symbol": {"type": "string", "description": "Function, method, or type name to read"},
                "startLine": {"type": "integer", "description": "Optional 1-based start line (overrides symbol lookup)"},
                "endLine": {"type": "integer", "description": "Optional 1-based end line when using startLine"},
                "contextLines": {"type": "integer", "description": "Extra lines around matched symbol (default 2)"},
                "maxLines": {"type": "integer", "description": "Max lines returned (default 120)"},
                "reads": {
                    "type": "array",
                    "description": "Optional batch list of {relPath, symbol?, startLine?, endLine?, maxLines?, contextLines?}",
                    "items": {"type": "object"},
                },
            },
            "required": ["project"],
        },
    },
    {
        "name": "andare_search",
        "description": "Deterministically search repository code (via rg/Python fallback) with bounded matches grouped by file.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "project": {"type": "string", "description": "Absolute path to target repository root"},
                "query": {"type": "string", "description": "Literal text or regex pattern to search for"},
                "pathPrefix": {"type": "string", "description": "Optional directory prefix filter"},
                "regex": {"type": "boolean", "description": "Treat query as regex (default false)"},
                "caseSensitive": {"type": "boolean", "description": "Case-sensitive search (default false)"},
                "maxMatches": {"type": "integer", "description": "Maximum total match lines returned (default 40)"},
                "maxFiles": {"type": "integer", "description": "Maximum matched files returned (default 15)"},
            },
            "required": ["project", "query"],
        },
    },
    {
        "name": "andare_run",
        "description": "Run a build, test, or git command locally and pre-filter verbose output so raw logs never bloat remote context (full raw log saved to disk).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "cwd": {"type": "string", "description": "Absolute working directory path"},
                "command": {"type": "string", "description": "Shell command to run"},
                "focus": {"type": "string", "description": "Optional summary focus when useLlm=true"},
                "timeoutSec": {"type": "integer", "description": "Command timeout in seconds (default 120)"},
                "useLlm": {"type": "boolean", "description": "Also summarize long output with local Ollama model (default false)"},
                "model": {"type": "string", "description": "Optional Ollama model ID when useLlm=true"},
            },
            "required": ["cwd", "command"],
        },
    },
]

LLM_TOOL_DEFINITIONS: list[dict[str, Any]] = [
    {
        "name": "andare_index",
        "description": "Build or refresh Andare's mtime-cached progressive repo index for a project.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "project": {"type": "string", "description": "Absolute path to target repository root"},
                "scout": {"type": "string", "description": "Optional Ollama scout model ID"},
            },
            "required": ["project"],
        },
    },
    {
        "name": "andare_locate",
        "description": "Locate the target file and <=75-line window matching a natural-language query using cached compaction + enum zoom, saving remote file-reading tokens.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "project": {"type": "string", "description": "Absolute path to target repository root"},
                "query": {"type": "string", "description": "What to find in the codebase"},
                "withCode": {"type": "boolean", "description": "Include numbered lines for the located window (default true)"},
                "locator": {"type": "string", "description": "Optional Ollama locator model ID"},
                "scout": {"type": "string", "description": "Optional Ollama scout model ID"},
            },
            "required": ["project", "query"],
        },
    },
    {
        "name": "andare_summarize",
        "description": "Compress verbose build logs, test output, or diffs into 3-5 concise bullets via a tiny local model.",
        "inputSchema": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "Raw text to summarize (provide text or filePath)"},
                "filePath": {"type": "string", "description": "Path to file/log to summarize"},
                "focus": {"type": "string", "description": "Optional focus, e.g. 'test counts, failures, and build status'"},
                "model": {"type": "string", "description": "Optional Ollama summarizer model ID"},
            },
        },
    },
    {
        "name": "andare_edit",
        "description": "Locate, generate a non-destructive edit locally, verify with the project's real build gate, and return the unified diff (applies only when apply=true).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "project": {"type": "string", "description": "Absolute path to target repository root"},
                "task": {"type": "string", "description": "Single-file coding task to perform"},
                "apply": {"type": "boolean", "description": "Write verified edit to disk (default false)"},
                "locator": {"type": "string", "description": "Optional Ollama locator model ID"},
                "coder": {"type": "string", "description": "Optional Ollama coder model ID"},
                "scout": {"type": "string", "description": "Optional Ollama scout model ID"},
                "verifyCmd": {"type": "string", "description": "Optional build check command override"},
                "noVerify": {"type": "boolean", "description": "Skip compile verification (default false)"},
            },
            "required": ["project", "task"],
        },
    },
]

TOOL_DEFINITIONS: list[dict[str, Any]] = DETERMINISTIC_TOOL_DEFINITIONS + LLM_TOOL_DEFINITIONS
DETERMINISTIC_TOOL_NAMES = {tool["name"] for tool in DETERMINISTIC_TOOL_DEFINITIONS}
LLM_TOOL_NAMES = {tool["name"] for tool in LLM_TOOL_DEFINITIONS}


def tools_for_profile(profile: str) -> list[dict[str, Any]]:
    if profile == "deterministic":
        return DETERMINISTIC_TOOL_DEFINITIONS
    if profile == "full":
        return TOOL_DEFINITIONS
    raise ValueError(f"Unknown MCP profile: {profile!r} (expected 'deterministic' or 'full')")


def _stderr_log(msg: str) -> None:
    print(msg, file=sys.stderr, flush=True)


def _read_lines(text: str) -> list[str]:
    norm = text.replace("\r\n", "\n")
    if norm.endswith("\n"):
        norm = norm[:-1]
    return norm.split("\n") if norm else []


def _format_numbered(lines: list[str], start_line: int, end_line: int) -> str:
    lo = max(1, start_line)
    hi = min(len(lines), end_line)
    return "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(lo, hi + 1))


def _call_andare_index(args: dict[str, Any], client: OllamaClient, log: Callable[[str], None]) -> dict[str, Any]:
    project_root = Path(args["project"]).resolve()
    scout = args.get("scout") or DEFAULT_SCOUT_MODEL
    indexed = build_or_load_index(project_root, client, scout, log=log)
    return {
        "indexedFiles": len(indexed),
        "repoIndexPath": str(project_cache_dir(project_root) / "repo-index.txt"),
    }


def _call_andare_locate(args: dict[str, Any], client: OllamaClient, log: Callable[[str], None]) -> dict[str, Any]:
    project_root = Path(args["project"]).resolve()
    query = str(args["query"])
    with_code = bool(args.get("withCode", True))
    scout = args.get("scout") or DEFAULT_SCOUT_MODEL
    locator = args.get("locator") or DEFAULT_LOCATOR_MODEL
    trace: list[str] = []

    indexed = build_or_load_index(project_root, client, scout, task=query, log=log)
    target = locate_target(query, indexed, client, locator, trace, log=log)
    source = target.path.read_text(encoding="utf-8", errors="replace")
    lines = _read_lines(source)

    out: dict[str, Any] = {
        "relPath": target.rel_path,
        "startLine": target.start_line,
        "endLine": target.end_line,
        "totalLines": len(lines),
    }
    if with_code:
        out["code"] = _format_numbered(lines, target.start_line, target.end_line)
    return out


def _call_andare_summarize(args: dict[str, Any], client: OllamaClient) -> dict[str, Any]:
    if args.get("text") is not None:
        raw = str(args["text"])
    elif args.get("filePath"):
        raw = Path(str(args["filePath"])).read_text(encoding="utf-8", errors="replace")
    else:
        raise ValueError("Provide either 'text' or 'filePath'.")
    model = args.get("model") or DEFAULT_SCOUT_MODEL
    focus = str(args.get("focus") or "")
    summary = summarize_text(raw, client, model=model, focus=focus)
    return {
        "summary": summary,
        "inputChars": len(raw),
        "outputChars": len(summary),
    }


def _call_andare_edit(args: dict[str, Any], client: OllamaClient, log: Callable[[str], None]) -> dict[str, Any]:
    project_root = Path(args["project"]).resolve()
    task = str(args["task"])
    apply_now = bool(args.get("apply", False))
    scout = args.get("scout") or DEFAULT_SCOUT_MODEL
    locator = args.get("locator") or DEFAULT_LOCATOR_MODEL
    coder = args.get("coder") or DEFAULT_CODER_MODEL
    no_verify = bool(args.get("noVerify", False))
    verify_override = args.get("verifyCmd")
    trace: list[str] = []

    indexed = build_or_load_index(project_root, client, scout, task=task, log=log)
    target = locate_target(task, indexed, client, locator, trace, log=log)
    original = target.path.read_text(encoding="utf-8", errors="replace")
    lines = _read_lines(original)

    anchor = pick_anchor(task, target, lines, client, coder, trace, log=log)
    code = generate_code(task, target, lines, anchor, client, coder, trace, log=log)
    if not code.strip():
        return {
            "verified": False,
            "applied": False,
            "relPath": target.rel_path,
            "startLine": target.start_line,
            "endLine": target.end_line,
            "diff": "",
            "errors": ["Empty code output from coder."],
        }

    candidate = apply_edit(original, anchor, code)
    verify_cmd: list[str] | None = None
    if not no_verify:
        verify_cmd = shlex.split(verify_override) if verify_override else detect_verify_command(project_root, target.rel_path)

    ok, errors = verify_candidate(project_root, target.path, original, candidate, verify_cmd)
    if not ok:
        repaired = repair_code(task, target, lines, anchor, code, errors, client, coder, trace, log=log)
        if repaired.strip():
            candidate = apply_edit(original, anchor, repaired)
            ok, errors = verify_candidate(project_root, target.path, original, candidate, verify_cmd)

    diff_text = format_unified_diff(target.rel_path, original, candidate) if ok else ""
    applied = False
    if ok and apply_now:
        target.path.write_text(candidate, encoding="utf-8")
        applied = True

    return {
        "verified": ok,
        "applied": applied,
        "relPath": target.rel_path,
        "startLine": target.start_line,
        "endLine": target.end_line,
        "diff": diff_text,
        "errors": errors,
    }


def _call_andare_outline(args: dict[str, Any]) -> dict[str, Any]:
    return build_repo_outline(
        Path(args["project"]),
        path_prefix=str(args.get("pathPrefix") or ""),
        include_tests=bool(args.get("includeTests", True)),
        max_symbols_per_file=int(args.get("maxSymbolsPerFile", 25)),
    )


def _call_andare_read_symbol(args: dict[str, Any]) -> dict[str, Any]:
    project_root = Path(args["project"])
    reads = args.get("reads")
    if reads is not None:
        if not isinstance(reads, list):
            raise ValueError("'reads' must be a list of read specs.")
        items = read_symbols_batch(
            project_root,
            reads,
            default_context_lines=int(args.get("contextLines", 2)),
            default_max_lines=int(args.get("maxLines", 120)),
        )
        return {"items": items}

    if not args.get("relPath"):
        raise ValueError("Provide either 'relPath' or 'reads'.")
    start_val = args.get("startLine")
    end_val = args.get("endLine")
    return read_symbol(
        project_root,
        str(args["relPath"]),
        symbol=str(args.get("symbol") or ""),
        start_line=int(start_val) if start_val is not None else None,
        end_line=int(end_val) if end_val is not None else None,
        context_lines=int(args.get("contextLines", 2)),
        max_lines=int(args.get("maxLines", 120)),
    )


def _call_andare_search(args: dict[str, Any]) -> dict[str, Any]:
    return search_repo(
        Path(args["project"]),
        str(args["query"]),
        path_prefix=str(args.get("pathPrefix") or ""),
        regex=bool(args.get("regex", False)),
        case_sensitive=bool(args.get("caseSensitive", False)),
        max_matches=int(args.get("maxMatches", 40)),
        max_files=int(args.get("maxFiles", 15)),
    )


def _call_andare_run(args: dict[str, Any], client: OllamaClient) -> dict[str, Any]:
    return run_filtered_command(
        Path(args["cwd"]),
        str(args["command"]),
        focus=str(args.get("focus") or ""),
        timeout_sec=int(args.get("timeoutSec", 120)),
        use_llm=bool(args.get("useLlm", False)),
        client=client,
        model=str(args.get("model") or DEFAULT_SCOUT_MODEL),
    )


def _format_single_symbol(item: dict[str, Any]) -> str:
    header = (
        f"--- {item['relPath']} L{item['startLine']}-{item['endLine']}/{item['totalLines']} "
        f"({item['symbol']}) ---"
    )
    if item.get("truncated"):
        header += " [truncated]"
    parts = [header]
    other = item.get("otherMatches") or []
    if other:
        parts.append("otherMatches: " + ", ".join(other))
    parts.append(str(item.get("code") or ""))
    return "\n".join(parts)


def format_tool_result(tool_name: str, payload: dict[str, Any], *, response_format: str = "text") -> str:
    """Render deterministic MCP tool outputs as compact plain text (or JSON when requested)."""
    if response_format == "json" or tool_name in LLM_TOOL_NAMES:
        return json.dumps(payload, indent=2)

    if tool_name == "andare_outline":
        return f"# {payload['fileCount']} files, {payload['totalLines']}L\n{payload['outline']}"

    if tool_name == "andare_read_symbol":
        if "items" in payload:
            return "\n\n".join(_format_single_symbol(item) for item in payload["items"])
        return _format_single_symbol(payload)

    if tool_name == "andare_search":
        header = (
            f"# {payload['returnedMatches']} matches in {payload['filesMatched']} files "
            f"(query: {payload['query']})"
        )
        if payload.get("truncated"):
            header += f" [truncated; total={payload['totalMatches']}]"
        lines = [header]
        for rel_path, hits in (payload.get("matchesByFile") or {}).items():
            lines.append(f"{rel_path}:")
            for ln, text in hits:
                lines.append(f"  {ln}: {text}")
        return "\n".join(lines)

    if tool_name == "andare_run":
        if not payload.get("filtered"):
            head = f"exit={payload['exitCode']} ({payload['durationSec']}s)"
            out = str(payload.get("output") or "").strip()
            return f"{head}\n{out}" if out else head

        head = (
            f"exit={payload['exitCode']} ({payload['durationSec']}s) "
            f"filtered={payload['rawLines']}L/{payload['rawChars']}c log={payload.get('logPath')}"
        )
        sections = [head]
        highlights = payload.get("highlights") or []
        if highlights:
            sections.append("[highlights]\n" + "\n".join(str(h) for h in highlights))
        tail = payload.get("tail") or []
        if tail:
            sections.append("[tail]\n" + "\n".join(str(t) for t in tail))
        llm_summary = payload.get("llmSummary")
        if llm_summary:
            sections.append(f"[llmSummary]\n{llm_summary}")
        return "\n".join(sections)

    return json.dumps(payload, indent=2)


def dispatch_tool(
    name: str,
    arguments: dict[str, Any],
    client: OllamaClient,
    log: Callable[[str], None] = _stderr_log,
    *,
    profile: str = "full",
) -> dict[str, Any]:
    if profile == "deterministic" and name in LLM_TOOL_NAMES:
        raise ValueError(
            f"Tool '{name}' is disabled in MCP --profile deterministic. "
            "Start MCP with `--profile full` or use the standalone CLI (`./andare edit|locate|walk|index|summarize`)."
        )
    if name == "andare_outline":
        return _call_andare_outline(arguments)
    if name == "andare_read_symbol":
        return _call_andare_read_symbol(arguments)
    if name == "andare_search":
        return _call_andare_search(arguments)
    if name == "andare_run":
        return _call_andare_run(arguments, client)
    if name == "andare_index":
        return _call_andare_index(arguments, client, log)
    if name == "andare_locate":
        return _call_andare_locate(arguments, client, log)
    if name == "andare_summarize":
        return _call_andare_summarize(arguments, client)
    if name == "andare_edit":
        return _call_andare_edit(arguments, client, log)
    raise ValueError(f"Unknown tool: {name}")


def handle_request(
    msg: dict[str, Any],
    client: OllamaClient,
    log: Callable[[str], None] = _stderr_log,
    *,
    profile: str = "full",
) -> dict[str, Any] | None:
    """Handle one parsed JSON-RPC 2.0 MCP message; return None for notifications."""
    if "id" not in msg or msg.get("id") is None:
        return None
    req_id = msg["id"]
    method = msg.get("method", "")
    params = msg.get("params") or {}

    try:
        if method == "initialize":
            proto = params.get("protocolVersion") or "2024-11-05"
            result: Any = {
                "protocolVersion": proto,
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "andare", "version": __version__},
            }
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = {"tools": tools_for_profile(profile)}
        elif method == "tools/call":
            tool_name = params.get("name", "")
            tool_args = params.get("arguments") or {}
            resp_format = str(tool_args.get("format") or "text").lower()
            try:
                payload = dispatch_tool(tool_name, tool_args, client, log=log, profile=profile)
                rendered = format_tool_result(tool_name, payload, response_format=resp_format)
                result = {
                    "content": [{"type": "text", "text": rendered}],
                    "isError": False,
                }
            except Exception as exc:
                result = {
                    "content": [{"type": "text", "text": f"Error: {exc}"}],
                    "isError": True,
                }
        else:
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32601, "message": f"Method not found: {method}"},
            }
        return {"jsonrpc": "2.0", "id": req_id, "result": result}
    except Exception as exc:
        return {
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {"code": -32603, "message": str(exc)},
        }


def serve_stdio(
    client: OllamaClient | None = None,
    stdin: Any = None,
    stdout: Any = None,
    *,
    profile: str = "deterministic",
) -> int:
    """Run newline-delimited JSON-RPC 2.0 MCP loop on stdio."""
    tools_for_profile(profile)
    active_client = client if client is not None else OllamaClient()
    in_stream = stdin if stdin is not None else sys.stdin
    out_stream = stdout if stdout is not None else sys.stdout

    for raw_line in in_stream:
        line = raw_line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as exc:
            err_resp = {
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32700, "message": f"Parse error: {exc}"},
            }
            out_stream.write(json.dumps(err_resp) + "\n")
            out_stream.flush()
            continue

        resp = handle_request(msg, active_client, log=_stderr_log, profile=profile)
        if resp is not None:
            out_stream.write(json.dumps(resp) + "\n")
            out_stream.flush()
    return 0
