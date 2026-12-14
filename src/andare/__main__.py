"""Andare v2 CLI entrypoint (`index`, `locate`, `summarize`, `mcp`, `walk`, `edit`, `exec`, `plan`, `runs`, `outline`, `read`, `search`, `run`)."""

from __future__ import annotations

import argparse
import json
import os
import re
import shlex
import subprocess
import sys
from pathlib import Path

from . import __version__
from .edit import resolve_target_window, run_edit_with_repairs
from .executor import (
    _atomic_write_json,
    execute_plan,
    list_runs,
    load_run_report,
    make_run_id,
    pack_step_context,
    rollback_run,
    runs_root,
)
from .index import build_or_load_index, project_cache_dir
from .locate import locate_target
from .mcp_server import format_tool_result, serve_stdio
from .ollama import (
    DEFAULT_CODER_MODEL,
    DEFAULT_LOCATOR_MODEL,
    DEFAULT_SCOUT_MODEL,
    ChatResult,
    OllamaClient,
)
from .outline import build_repo_outline, read_symbol
from .plan import generate_local_plan, load_plan, plan_schema_guide, validate_plan
from .runner import run_filtered_command
from .search import search_repo
from .summarize import summarize_text
from .verify import detect_verify_command, format_unified_diff

_LINES_ARG_RE = re.compile(r"^L?(\d+)(?:-L?(\d+))?$", re.IGNORECASE)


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


def _parse_lines_arg(raw: str | None) -> tuple[int | None, int | None]:
    if not raw:
        return None, None
    m = _LINES_ARG_RE.match(raw.strip())
    if not m:
        raise ValueError(f"Invalid --lines format '{raw}'. Use START or START-END (e.g. 40-90).")
    s = int(m.group(1))
    e = int(m.group(2)) if m.group(2) else None
    return s, e


def _make_logger(json_mode: bool):
    if json_mode:
        return lambda msg: print(msg, file=sys.stderr, flush=True)
    return print


def cmd_index(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient()
    indexed = build_or_load_index(project_root, client, args.scout)
    print(f"Indexed {len(indexed)} files -> {project_cache_dir(project_root) / 'repo-index.txt'}")
    return 0


def cmd_locate(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient()
    log = _make_logger(bool(args.json))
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
    log = _make_logger(bool(args.json))
    client = OllamaClient(num_ctx=args.num_ctx, think=bool(args.think))
    trace = [
        "# Andare v2 Edit Trace",
        f"- Project: `{project_root}`",
        f"- Scout: `{args.scout}`",
        f"- Locator: `{args.locator}`",
        f"- Coder: `{args.coder}`",
        f"- Task: {args.task}",
        "",
    ]
    metrics: list[ChatResult] = []

    try:
        start_ln, end_ln = _parse_lines_arg(args.lines)
        target = resolve_target_window(
            project_root,
            rel_path=args.file,
            symbol=args.symbol,
            start_line=start_ln,
            end_line=end_ln,
            search_query=args.search,
            task=args.task,
            client=client,
            scout_model=args.scout,
            locator_model=args.locator,
            trace=trace,
            log=log,
        )
        original = target.path.read_text(encoding="utf-8", errors="replace")
        extra_ctx = pack_step_context(project_root, args.context or [])

        verify_cmd: list[str] | None = None
        if not args.no_verify:
            verify_cmd = (
                shlex.split(args.verify_cmd)
                if args.verify_cmd
                else detect_verify_command(project_root, target.rel_path)
            )
        if verify_cmd:
            log(f"Verifying with: {' '.join(verify_cmd)}")

        edit_mode = "replace_window" if (args.symbol and (target.end_line - target.start_line + 1) <= 60) else "patch"
        ok, candidate, errors, repairs_used = run_edit_with_repairs(
            project_root,
            args.task,
            target,
            original,
            client,
            args.coder,
            trace,
            verify_cmd=verify_cmd,
            extra_context=extra_ctx,
            max_repairs=args.max_repairs,
            mode=edit_mode,
            metrics=metrics,
            log=log,
        )
        if not ok:
            err_msg = errors[0] if errors else "Verification failed."
            if args.json:
                print(
                    json.dumps(
                        {
                            "verified": False,
                            "applied": False,
                            "relPath": target.rel_path,
                            "startLine": target.start_line,
                            "endLine": target.end_line,
                            "repairsUsed": repairs_used,
                            "errors": errors,
                        },
                        indent=2,
                    )
                )
            else:
                print(f"Aborted invalid edit to {target.rel_path}: {err_msg}")
            return 1

        if candidate == original:
            if args.json:
                print(
                    json.dumps(
                        {
                            "verified": True,
                            "applied": False,
                            "relPath": target.rel_path,
                            "startLine": target.start_line,
                            "endLine": target.end_line,
                            "repairsUsed": repairs_used,
                            "diff": "",
                        },
                        indent=2,
                    )
                )
            else:
                print(f"No changes produced for {target.rel_path}.")
            return 0

        diff_text = format_unified_diff(target.rel_path, original, candidate)
        trace.append(f"## Diff\n```diff\n{diff_text}```\n")

        applied = False
        if not args.dry_run:
            if args.yes:
                apply_now = True
            elif args.json:
                apply_now = False
            else:
                print()
                print(diff_text)
                try:
                    answer = input(f"Apply to {target.rel_path}? [y/N] ").strip().lower()
                except EOFError:
                    answer = ""
                apply_now = answer in ("y", "yes")

            if apply_now:
                target.path.write_text(candidate, encoding="utf-8")
                applied = True
                trace.append("Outcome: Applied\n")
            else:
                trace.append("Outcome: Declined\n")

        if args.json:
            print(
                json.dumps(
                    {
                        "verified": True,
                        "applied": applied,
                        "dryRun": bool(args.dry_run),
                        "relPath": target.rel_path,
                        "startLine": target.start_line,
                        "endLine": target.end_line,
                        "repairsUsed": repairs_used,
                        "localTokens": {
                            "prompt": sum(m.prompt_tokens for m in metrics),
                            "output": sum(m.output_tokens for m in metrics),
                            "calls": len(metrics),
                        },
                        "diff": diff_text,
                    },
                    indent=2,
                )
            )
        else:
            if args.dry_run or args.yes:
                print()
                print(diff_text)
            if args.dry_run:
                print("Dry run: edit verified cleanly and not written to disk.")
            elif applied:
                print(f"Applied edit to {target.rel_path}.")
            else:
                print(f"Edit declined: {target.rel_path}.")
        return 0
    finally:
        trace_path = _write_trace(project_root, trace)
        log(f"Trace saved: {trace_path}")


def _spawn_background_exec(args: argparse.Namespace, project_root: Path) -> int:
    run_id = args.run_id or make_run_id()
    run_dir = runs_root(project_root) / run_id
    run_dir.mkdir(parents=True, exist_ok=True)
    log_path = run_dir / "worker.log"
    state_path = run_dir / "state.json"
    report_path = run_dir / "report.json"

    plan_arg = args.plan
    if plan_arg == "-":
        raw = sys.stdin.read()
        staged_plan = run_dir / "input-plan.txt"
        staged_plan.write_text(raw, encoding="utf-8")
        plan_arg = str(staged_plan)
    elif plan_arg:
        plan_arg = str(Path(plan_arg).resolve())

    child_argv = [sys.executable, "-m", "andare", "exec"]
    if plan_arg:
        child_argv.append(plan_arg)
    child_argv.extend(["--project", str(project_root), "--run-id", run_id, "--json"])
    if args.dry_run:
        child_argv.append("--dry-run")
    if args.resume:
        child_argv.extend(["--resume", args.resume])
    if args.rollback_on_fail:
        child_argv.append("--rollback-on-fail")
    if args.continue_on_error:
        child_argv.append("--continue-on-error")
    if args.max_repairs is not None:
        child_argv.extend(["--max-repairs", str(args.max_repairs)])
    if args.coder:
        child_argv.extend(["--coder", args.coder])
    if args.locator:
        child_argv.extend(["--locator", args.locator])
    if args.scout:
        child_argv.extend(["--scout", args.scout])
    if args.num_ctx:
        child_argv.extend(["--num-ctx", str(args.num_ctx)])
    if args.think:
        child_argv.append("--think")
    if args.verify_cmd:
        child_argv.extend(["--verify-cmd", args.verify_cmd])
    if args.no_verify:
        child_argv.append("--no-verify")
    if args.report_file:
        child_argv.extend(["--report-file", str(Path(args.report_file).resolve())])

    src_dir = str(Path(__file__).resolve().parents[1])
    env = dict(os.environ)
    existing_pp = env.get("PYTHONPATH", "")
    env["PYTHONPATH"] = f"{src_dir}{os.pathsep}{existing_pp}" if existing_pp else src_dir

    _atomic_write_json(
        state_path,
        {
            "runId": run_id,
            "project": str(project_root),
            "status": "starting",
            "logPath": str(log_path),
            "reportPath": str(report_path),
        },
    )

    with open(log_path, "ab") as log_fh:
        proc = subprocess.Popen(
            child_argv,
            cwd=str(project_root),
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=log_fh,
            stderr=log_fh,
            start_new_session=True,
        )

    _atomic_write_json(
        state_path,
        {
            "runId": run_id,
            "project": str(project_root),
            "status": "running",
            "pid": proc.pid,
            "logPath": str(log_path),
            "reportPath": str(report_path),
        },
    )

    payload = {
        "runId": run_id,
        "status": "started",
        "pid": proc.pid,
        "statePath": str(state_path),
        "logPath": str(log_path),
        "reportPath": str(report_path),
    }
    if args.json:
        print(json.dumps(payload, indent=2))
    else:
        print(f"Started background run {run_id} (PID {proc.pid})")
        print(f"  Check status: ./andare runs --project {project_root} --show {run_id}")
        print(f"  Worker log:   {log_path}")
    return 0


def cmd_exec(args: argparse.Namespace) -> int:
    if args.schema:
        guide = plan_schema_guide()
        if args.json:
            print(json.dumps({"schema": guide}, indent=2))
        else:
            print(guide)
        return 0

    project_root = Path(args.project).resolve()
    if not args.plan and not args.resume:
        print("Error: provide a plan file (or '-' for stdin), --resume <run_id>, or --schema.", file=sys.stderr)
        return 2

    if args.background:
        bg_project = project_root
        if args.plan and args.plan != "-":
            try:
                bg_project = load_plan(args.plan, default_project=project_root).project
            except Exception:
                bg_project = project_root
        return _spawn_background_exec(args, bg_project)

    log = _make_logger(bool(args.json))
    if args.plan == "-":
        raw = sys.stdin.read()
        plan = load_plan("stdin.json" if raw.lstrip().startswith("{") else "stdin.md", raw_text=raw, default_project=project_root)
    elif args.plan:
        plan = load_plan(args.plan, default_project=project_root)
    else:
        # Resume from existing run's saved plan.json
        runs = list_runs(project_root)
        target_id = args.resume
        if target_id == "latest" and runs:
            target_id = str(runs[0]["runId"])
        saved_plan = runs_root(project_root) / str(target_id) / "plan.json"
        if not saved_plan.is_file():
            print(f"Error: saved plan not found for resume run '{args.resume}'.", file=sys.stderr)
            return 1
        plan = load_plan(saved_plan, default_project=project_root)

    if args.verify_cmd:
        plan.verify_cmd = args.verify_cmd
    if args.max_repairs is not None:
        plan.max_repairs = max(0, int(args.max_repairs))
    if args.rollback_on_fail:
        plan.rollback_on_fail = True
    if args.continue_on_error:
        plan.continue_on_error = True

    val_errs = validate_plan(plan)
    if val_errs:
        if args.json:
            print(json.dumps({"status": "failed", "errors": val_errs}, indent=2))
        else:
            print("Invalid plan:\n- " + "\n- ".join(val_errs), file=sys.stderr)
        return 1

    client = OllamaClient(num_ctx=args.num_ctx, think=bool(args.think))
    report = execute_plan(
        plan,
        client,
        coder_model=args.coder,
        locator_model=args.locator,
        scout_model=args.scout,
        dry_run=bool(args.dry_run),
        rollback_on_fail=bool(args.rollback_on_fail) if args.rollback_on_fail else None,
        continue_on_error=bool(args.continue_on_error) if args.continue_on_error else None,
        max_repairs=args.max_repairs,
        no_verify=bool(args.no_verify),
        resume_run_id=args.resume,
        run_id=args.run_id,
        log=log,
    )

    if args.report_file:
        out_p = Path(args.report_file).resolve()
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(report.to_dict(), indent=2) + "\n", encoding="utf-8")

    if args.json:
        print(json.dumps(report.to_dict(), indent=2))
    else:
        print()
        print(report.format_summary())
    return 0 if report.status == "completed" else 1


def cmd_plan(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    log = _make_logger(bool(args.json))
    client = OllamaClient(num_ctx=args.num_ctx, think=bool(args.think))
    plan = generate_local_plan(
        args.goal,
        project_root,
        client,
        planner_model=args.planner,
        verify_cmd=args.verify_cmd,
        max_steps=args.max_steps,
        log=log,
    )
    if args.out:
        out_path = Path(args.out).resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(plan.to_dict(), indent=2) + "\n", encoding="utf-8")
        log(f"Plan saved: {out_path}")

    if args.execute:
        report = execute_plan(
            plan,
            client,
            coder_model=args.planner,
            locator_model=args.planner,
            log=log,
        )
        if args.json:
            print(json.dumps(report.to_dict(), indent=2))
        else:
            print()
            print(report.format_summary())
        return 0 if report.status == "completed" else 1

    if args.json:
        print(json.dumps(plan.to_dict(), indent=2))
    else:
        print(f"Goal: {plan.goal}")
        for idx, s in enumerate(plan.steps, start=1):
            tgt = f" {s.file}" if s.file else ""
            sym = f"#{s.symbol}" if s.symbol else ""
            desc = s.task or s.command or ""
            print(f"  {idx}. [{s.action}{tgt}{sym}] {desc}")
    return 0


def cmd_runs(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    if args.rollback:
        res = rollback_run(project_root, args.rollback)
        if args.json:
            print(json.dumps(res, indent=2))
        else:
            print(f"Rolled back run {res['runId']}: {len(res['restoredFiles'])} restored, {len(res['deletedFiles'])} deleted")
        return 0

    if args.show:
        data = load_run_report(project_root, args.show)
        if args.json:
            print(json.dumps(data, indent=2))
        else:
            print(f"Run {data.get('runId')}: {str(data.get('status', '')).upper()} — {data.get('goal', '')}")
            for st in data.get("steps") or []:
                tgt = f" [{st['file']}]" if st.get("file") else ""
                print(f"  - {st.get('id')} ({st.get('action')}{tgt}): {st.get('status')}")
            if data.get("errors"):
                print("Errors: " + "; ".join(data["errors"][:3]))
        return 0

    runs = list_runs(project_root)
    if args.json:
        print(json.dumps({"runs": runs}, indent=2))
    else:
        if not runs:
            print(f"No runs recorded for {project_root}")
        else:
            for r in runs[:20]:
                print(f"{r['runId']}  {r['status']:10s}  {r['updatedAt']}  {r['goal']}")
    return 0


def cmd_outline(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    res = build_repo_outline(
        project_root,
        path_prefix=args.prefix or "",
        include_tests=not args.no_tests,
        max_symbols_per_file=args.max_symbols,
    )
    if args.json:
        print(json.dumps(res, indent=2))
    else:
        print(format_tool_result("andare_outline", res))
    return 0


def cmd_read(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    start_ln, end_ln = _parse_lines_arg(args.lines)
    res = read_symbol(
        project_root,
        args.rel_path,
        symbol=args.symbol or "",
        start_line=start_ln,
        end_line=end_ln,
        context_lines=args.context,
        max_lines=args.max_lines,
    )
    if args.json:
        print(json.dumps(res, indent=2))
    else:
        print(format_tool_result("andare_read_symbol", res))
    return 0


def cmd_search(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    res = search_repo(
        project_root,
        args.query,
        path_prefix=args.prefix or "",
        regex=bool(args.regex),
        case_sensitive=bool(args.case_sensitive),
        max_matches=args.max_matches,
        max_files=args.max_files,
    )
    if args.json:
        print(json.dumps(res, indent=2))
    else:
        print(format_tool_result("andare_search", res))
    return 0


def cmd_run(args: argparse.Namespace) -> int:
    project_root = Path(args.project).resolve()
    client = OllamaClient() if args.llm else None
    res = run_filtered_command(
        project_root,
        args.command,
        focus=args.focus or "",
        timeout_sec=args.timeout,
        use_llm=bool(args.llm),
        client=client,
        model=args.model,
    )
    if args.json:
        print(json.dumps(res, indent=2))
    else:
        print(format_tool_result("andare_run", res))
    return 0 if int(res.get("exitCode", 1)) == 0 else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="andare", description="Andare v2 local coding & plan-execution CLI")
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

    p_edit = sub.add_parser("edit", help="Target, generate edit, verify build, and apply diff")
    p_edit.add_argument("task", help="Coding task to perform")
    p_edit.add_argument("--project", default=".", help="Target repository root")
    p_edit.add_argument("--file", default=None, help="Explicit relative file path (skips repo locate)")
    p_edit.add_argument("--symbol", default=None, help="Explicit symbol name within --file")
    p_edit.add_argument("--lines", default=None, help="Explicit line or range START or START-END within --file")
    p_edit.add_argument("--search", default=None, help="Find line matching query within --file")
    p_edit.add_argument("--context", action="append", default=[], help="Extra context ref (file, file:Symbol, file:L1-L40)")
    p_edit.add_argument("--max-repairs", type=int, default=2, help="Max repair passes on verify failure (default 2)")
    p_edit.add_argument("--num-ctx", type=int, default=8192, help="Ollama context window (default 8192)")
    p_edit.add_argument("--think", action="store_true", help="Allow thinking tokens (default sends think=false)")
    p_edit.add_argument("--yes", "-y", action="store_true", help="Apply verified edit without prompt")
    p_edit.add_argument("--dry-run", action="store_true", help="Verify and print diff without writing")
    p_edit.add_argument("--json", action="store_true", help="Print JSON only to stdout")
    p_edit.add_argument("--scout", default=DEFAULT_SCOUT_MODEL, help="Scout summarization model")
    p_edit.add_argument("--locator", default=DEFAULT_LOCATOR_MODEL, help="Locator enum selection model")
    p_edit.add_argument("--coder", default=DEFAULT_CODER_MODEL, help="Coder anchor + code model")
    p_edit.add_argument("--verify-cmd", default=None, help="Override verification command")
    p_edit.add_argument("--no-verify", action="store_true", help="Skip compile verification")
    p_edit.set_defaults(func=cmd_edit)

    p_exec = sub.add_parser("exec", help="Execute a JSON/Markdown plan locally and return a compact completion report")
    p_exec.add_argument("plan", nargs="?", default=None, help="Path to plan (.json/.md) or '-' for stdin")
    p_exec.add_argument("--project", default=".", help="Default repository root if not specified in plan")
    p_exec.add_argument("--json", action="store_true", help="Emit JSON report to stdout")
    p_exec.add_argument("--dry-run", action="store_true", help="Verify and diff all edits, then restore workspace")
    p_exec.add_argument("--background", action="store_true", help="Run detached in background and print runId/statePath")
    p_exec.add_argument("--resume", default=None, help="Resume an incomplete runId (or 'latest')")
    p_exec.add_argument("--rollback-on-fail", action="store_true", help="Restore workspace if any step or final verify fails")
    p_exec.add_argument("--continue-on-error", action="store_true", help="Continue remaining steps after a failed step")
    p_exec.add_argument("--max-repairs", type=int, default=None, help="Override max repair passes per step/verify")
    p_exec.add_argument("--coder", default=DEFAULT_CODER_MODEL, help="Coder model")
    p_exec.add_argument("--locator", default=DEFAULT_LOCATOR_MODEL, help="Locator model")
    p_exec.add_argument("--scout", default=DEFAULT_SCOUT_MODEL, help="Scout model")
    p_exec.add_argument("--num-ctx", type=int, default=8192, help="Ollama context window (default 8192)")
    p_exec.add_argument("--think", action="store_true", help="Allow thinking tokens (default sends think=false)")
    p_exec.add_argument("--verify-cmd", default=None, help="Override final verification command")
    p_exec.add_argument("--no-verify", action="store_true", help="Skip step and final verification")
    p_exec.add_argument("--report-file", default=None, help="Also write JSON report to this file")
    p_exec.add_argument("--schema", action="store_true", help="Print supported JSON and Markdown plan format")
    p_exec.add_argument("--run-id", default=None, help=argparse.SUPPRESS)
    p_exec.set_defaults(func=cmd_exec)

    p_plan = sub.add_parser("plan", help="Generate a structured multi-step plan locally from repo outline")
    p_plan.add_argument("goal", help="Coding goal to plan")
    p_plan.add_argument("--project", default=".", help="Target repository root")
    p_plan.add_argument("--planner", default=DEFAULT_LOCATOR_MODEL, help="Local planner model")
    p_plan.add_argument("--out", default=None, help="Write generated plan JSON to file")
    p_plan.add_argument("--execute", action="store_true", help="Immediately execute the generated plan")
    p_plan.add_argument("--verify-cmd", default=None, help="Final verification command for generated plan")
    p_plan.add_argument("--max-steps", type=int, default=6, help="Maximum plan steps (default 6)")
    p_plan.add_argument("--num-ctx", type=int, default=8192, help="Ollama context window (default 8192)")
    p_plan.add_argument("--think", action="store_true", help="Allow thinking tokens")
    p_plan.add_argument("--json", action="store_true", help="Print JSON output")
    p_plan.set_defaults(func=cmd_plan)

    p_runs = sub.add_parser("runs", help="Inspect or rollback recorded `exec` runs")
    p_runs.add_argument("--project", default=".", help="Target repository root")
    p_runs.add_argument("--show", nargs="?", const="latest", default=None, help="Show report/state for runId or 'latest'")
    p_runs.add_argument("--rollback", nargs="?", const="latest", default=None, help="Rollback workspace for runId or 'latest'")
    p_runs.add_argument("--json", action="store_true", help="Print JSON output")
    p_runs.set_defaults(func=cmd_runs)

    p_out = sub.add_parser("outline", help="Zero-LLM repository symbol & file outline")
    p_out.add_argument("--project", default=".", help="Target repository root")
    p_out.add_argument("--prefix", default="", help="Optional directory prefix filter")
    p_out.add_argument("--no-tests", action="store_true", help="Exclude test directories")
    p_out.add_argument("--max-symbols", type=int, default=25, help="Max symbols per file (default 25)")
    p_out.add_argument("--json", action="store_true", help="Print JSON output")
    p_out.set_defaults(func=cmd_outline)

    p_read = sub.add_parser("read", help="Zero-LLM targeted symbol or line-range reader")
    p_read.add_argument("rel_path", help="Relative path from project root")
    p_read.add_argument("--project", default=".", help="Target repository root")
    p_read.add_argument("--symbol", default="", help="Symbol name to read")
    p_read.add_argument("--lines", default=None, help="Line or range START or START-END")
    p_read.add_argument("--context", type=int, default=2, help="Context lines around symbol (default 2)")
    p_read.add_argument("--max-lines", type=int, default=120, help="Max lines returned (default 120)")
    p_read.add_argument("--json", action="store_true", help="Print JSON output")
    p_read.set_defaults(func=cmd_read)

    p_search = sub.add_parser("search", help="Zero-LLM bounded repository search grouped by file")
    p_search.add_argument("query", help="Literal text or regex pattern")
    p_search.add_argument("--project", default=".", help="Target repository root")
    p_search.add_argument("--prefix", default="", help="Optional directory prefix filter")
    p_search.add_argument("--regex", action="store_true", help="Treat query as regex")
    p_search.add_argument("--case-sensitive", action="store_true", help="Case-sensitive match")
    p_search.add_argument("--max-matches", type=int, default=40, help="Max total matches (default 40)")
    p_search.add_argument("--max-files", type=int, default=15, help="Max files (default 15)")
    p_search.add_argument("--json", action="store_true", help="Print JSON output")
    p_search.set_defaults(func=cmd_search)

    p_run = sub.add_parser("run", help="Run a command and return pre-filtered compact output")
    p_run.add_argument("command", help="Shell command to execute")
    p_run.add_argument("--project", default=".", help="Working directory")
    p_run.add_argument("--timeout", type=int, default=120, help="Timeout seconds (default 120)")
    p_run.add_argument("--llm", action="store_true", help="Also summarize verbose output with local Ollama")
    p_run.add_argument("--focus", default="", help="Optional focus when --llm is set")
    p_run.add_argument("--model", default=DEFAULT_SCOUT_MODEL, help="Local model when --llm is set")
    p_run.add_argument("--json", action="store_true", help="Print JSON output")
    p_run.set_defaults(func=cmd_run)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
