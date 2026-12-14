"""Andare v2 CLI entrypoint (`index`, `walk`, `edit`)."""

from __future__ import annotations

import argparse
import json
import shlex
import sys
from pathlib import Path

from . import __version__
from .edit import apply_edit, generate_code, pick_anchor, repair_code
from .index import build_or_load_index, project_cache_dir
from .locate import locate_target
from .mcp_server import serve_stdio
from .ollama import (
    DEFAULT_CODER_MODEL,
    DEFAULT_LOCATOR_MODEL,
    DEFAULT_SCOUT_MODEL,
    OllamaClient,
)
from .summarize import summarize_text
from .verify import detect_verify_command, format_unified_diff, verify_candidate


def _write_trace(project_root: Path, trace: list[str]) -> Path:
    cache_dir = project_cache_dir(project_root)
    cache_dir.mkdir(parents=True, exist_ok=True)
    trace_path = cache_dir / "last-run.md"
    trace_path.write_text("\n".join(trace) + "\n", encoding="utf-8")
    return trace_path


def _read_lines(text: str) -> list[str]:
    norm = text.replace("\r\n", "\n")
    if norm.endswith("\n"):
        norm = norm[:-1]
    return norm.split("\n") if norm else []


def cmd_index(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient()
    indexed = build_or_load_index(project_root, client, args.scout)
    print(f"Indexed {len(indexed)} files -> {project_cache_dir(project_root) / 'repo-index.txt'}")
    return 0


def cmd_locate(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient()
    log = (lambda msg: print(msg, file=sys.stderr, flush=True)) if args.json else print
    trace = [
        "# Andare v2 Locate Trace",
        f"- Project: `{project_root}`",
        f"- Query: {args.query}",
        "",
    ]
    indexed = build_or_load_index(project_root, client, args.scout, task=args.query, log=log)
    target = locate_target(args.query, indexed, client, args.locator, trace, log=log)
    source = target.path.read_text(encoding="utf-8", errors="replace")
    lines = _read_lines(source)
    lo = max(1, target.start_line)
    hi = min(len(lines), target.end_line)
    _write_trace(project_root, trace)

    if args.json:
        payload: dict[str, object] = {
            "relPath": target.rel_path,
            "startLine": lo,
            "endLine": hi,
            "totalLines": len(lines),
        }
        if args.with_code:
            payload["code"] = "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(lo, hi + 1))
        print(json.dumps(payload, indent=2))
    else:
        print(f"{target.rel_path}:L{lo}-L{hi}")
        if args.with_code:
            print("\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(lo, hi + 1)))
    return 0


def cmd_summarize(args: argparse.Namespace) -> int:
    raw = (
        Path(args.file).read_text(encoding="utf-8", errors="replace")
        if args.file
        else sys.stdin.read()
    )
    client = OllamaClient()
    print(summarize_text(raw, client, model=args.model, focus=args.focus or ""))
    return 0


def cmd_mcp(args: argparse.Namespace) -> int:
    return serve_stdio(profile=args.profile)


def cmd_walk(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient()
    trace = [
        "# Andare v2 Walk Trace",
        f"- Project: `{project_root}`",
        f"- Question: {args.question}",
        "",
    ]
    indexed = build_or_load_index(project_root, client, args.scout, task=args.question)
    target = locate_target(args.question, indexed, client, args.locator, trace)
    original = target.path.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
    lines = _read_lines(original)
    lo = max(1, target.start_line)
    hi = min(len(lines), target.end_line)
    snippet = "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(lo, hi + 1))

    res = client.chat(
        args.locator,
        [
            {
                "role": "system",
                "content": (
                    "Explain concisely how the selected code answers the user's question, "
                    "and suggest a tight one-sentence `./andare edit ...` prompt if an edit is needed."
                ),
            },
            {
                "role": "user",
                "content": f"Question: {args.question}\nFile: {target.rel_path} (L{lo}-L{hi})\n\n{snippet}",
            },
        ],
        max_tokens=320,
        temperature=0.2,
    )
    print()
    print(res.content.strip())
    trace.append(f"## Walk Answer\n{res.content.strip()}\n")
    trace_path = _write_trace(project_root, trace)
    print(f"\nTrace saved: {trace_path}")
    return 0


def cmd_edit(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient()
    trace = [
        "# Andare v2 Edit Trace",
        f"- Project: `{project_root}`",
        f"- Scout: `{args.scout}`",
        f"- Locator: `{args.locator}`",
        f"- Coder: `{args.coder}`",
        f"- Task: {args.task}",
        "",
    ]

    try:
        indexed = build_or_load_index(project_root, client, args.scout, task=args.task)
        target = locate_target(args.task, indexed, client, args.locator, trace)
        original = target.path.read_text(encoding="utf-8", errors="replace")
        lines = _read_lines(original)

        anchor = pick_anchor(args.task, target, lines, client, args.coder, trace)
        code = generate_code(args.task, target, lines, anchor, client, args.coder, trace)
        if not code.strip():
            print(f"Aborted: empty code output for {target.rel_path}.")
            return 1

        candidate = apply_edit(original, anchor, code)
        if candidate == original:
            print(f"No changes produced for {target.rel_path}.")
            return 0

        verify_cmd: list[str] | None = None
        if not args.no_verify:
            verify_cmd = shlex.split(args.verify_cmd) if args.verify_cmd else detect_verify_command(project_root, target.rel_path)

        if verify_cmd:
            print(f"Verifying with: {' '.join(verify_cmd)}")
        ok, errors = verify_candidate(project_root, target.path, original, candidate, verify_cmd)
        trace.append(f"## Phase B4a: Verify\nPassed: {ok}\n")
        if not ok:
            trace.append("Errors:\n- " + "\n- ".join(errors) + "\n")
            print(f"Verification failed ({errors[0]}) — running 1 repair...")
            repaired_code = repair_code(args.task, target, lines, anchor, code, errors, client, args.coder, trace)
            if not repaired_code.strip():
                print(f"Aborted: empty repair output for {target.rel_path}.")
                return 1
            candidate = apply_edit(original, anchor, repaired_code)
            ok, errors = verify_candidate(project_root, target.path, original, candidate, verify_cmd)
            trace.append(f"## Phase B4c: Verify After Repair\nPassed: {ok}\n")
            if not ok:
                trace.append("Errors:\n- " + "\n- ".join(errors) + "\n")
                print(f"Aborted invalid edit to {target.rel_path}: {errors[0]}")
                return 1

        diff_text = format_unified_diff(target.rel_path, original, candidate)
        print()
        print(diff_text)
        trace.append(f"## Diff\n```diff\n{diff_text}```\n")

        if args.dry_run:
            print("Dry run: edit verified cleanly and not written to disk.")
            return 0

        if args.yes:
            apply_now = True
        else:
            try:
                answer = input(f"Apply to {target.rel_path}? [y/N] ").strip().lower()
            except EOFError:
                answer = ""
            apply_now = answer in ("y", "yes")

        if apply_now:
            target.path.write_text(candidate, encoding="utf-8")
            print(f"Applied edit to {target.rel_path}.")
            trace.append("Outcome: Applied\n")
        else:
            print(f"Edit declined: {target.rel_path}.")
            trace.append("Outcome: Declined\n")
        return 0
    finally:
        trace_path = _write_trace(project_root, trace)
        print(f"Trace saved: {trace_path}")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="andare", description="Andare v2 minimal local coding agent")
    parser.add_argument("--version", action="version", version=f"andare {__version__}")
    sub = parser.add_subparsers(dest="command", required=True)

    p_idx = sub.add_parser("index", help="Build or refresh the lazy disk repo index")
    p_idx.add_argument("--project", default=".", help="Target repository root")
    p_idx.add_argument("--scout", default=DEFAULT_SCOUT_MODEL, help="Scout summarization model")
    p_idx.set_defaults(func=cmd_index)

    p_loc = sub.add_parser("locate", help="Locate target file and <=75-line window for a query")
    p_loc.add_argument("query", help="What to find in the codebase")
    p_loc.add_argument("--project", default=".", help="Target repository root")
    p_loc.add_argument("--scout", default=DEFAULT_SCOUT_MODEL, help="Scout summarization model")
    p_loc.add_argument("--locator", default=DEFAULT_LOCATOR_MODEL, help="Locator enum selection model")
    p_loc.add_argument("--json", action="store_true", help="Print JSON only to stdout")
    p_loc.add_argument("--with-code", action="store_true", help="Include numbered code snippet")
    p_loc.set_defaults(func=cmd_locate)

    p_sum = sub.add_parser("summarize", help="Summarize stdin or a file into 3-5 concise bullets")
    p_sum.add_argument("--file", default=None, help="File path to summarize (reads stdin if omitted)")
    p_sum.add_argument("--model", default=DEFAULT_SCOUT_MODEL, help="Summarizer model")
    p_sum.add_argument("--focus", default="", help="Optional summary focus")
    p_sum.set_defaults(func=cmd_summarize)

    p_mcp = sub.add_parser("mcp", help="Run JSON-RPC 2.0 MCP stdio server")
    p_mcp.add_argument(
        "--profile",
        choices=["deterministic", "full"],
        default="deterministic",
        help="Tool profile: deterministic (zero-LLM context tools, default) or full (adds local-LLM index/locate/summarize/edit)",
    )
    p_mcp.set_defaults(func=cmd_mcp)

    p_walk = sub.add_parser("walk", help="Locate relevant code and explain it without editing")
    p_walk.add_argument("question", help="Question about the codebase")
    p_walk.add_argument("--project", default=".", help="Target repository root")
    p_walk.add_argument("--scout", default=DEFAULT_SCOUT_MODEL, help="Scout summarization model")
    p_walk.add_argument("--locator", default=DEFAULT_LOCATOR_MODEL, help="Locator/explainer model")
    p_walk.set_defaults(func=cmd_walk)

    p_edit = sub.add_parser("edit", help="Locate, generate raw edit, verify build, and apply diff")
    p_edit.add_argument("task", help="Coding task to perform")
    p_edit.add_argument("--project", default=".", help="Target repository root")
    p_edit.add_argument("--yes", "-y", action="store_true", help="Apply verified edit without prompt")
    p_edit.add_argument("--dry-run", action="store_true", help="Verify and print diff without writing")
    p_edit.add_argument("--scout", default=DEFAULT_SCOUT_MODEL, help="Scout summarization model")
    p_edit.add_argument("--locator", default=DEFAULT_LOCATOR_MODEL, help="Locator enum selection model")
    p_edit.add_argument("--coder", default=DEFAULT_CODER_MODEL, help="Coder anchor + code model")
    p_edit.add_argument("--verify-cmd", default=None, help="Override verification command")
    p_edit.add_argument("--no-verify", action="store_true", help="Skip compile verification")
    p_edit.set_defaults(func=cmd_edit)
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
