"""Autonomous local plan executor with atomic backups, rollback, resume, and compact reporting."""

from __future__ import annotations

import json
import os
import re
import shlex
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from .edit import (
    _split_lines,
    apply_exact_replace,
    generate_new_file,
    repair_new_file,
    resolve_target_window,
    run_edit_with_repairs,
)
from .index import build_or_load_index, project_cache_dir
from .locate import TargetWindow
from .ollama import (
    DEFAULT_CODER_MODEL,
    DEFAULT_LOCATOR_MODEL,
    DEFAULT_SCOUT_MODEL,
    ChatResult,
    OllamaClient,
)
from .outline import read_symbol
from .plan import ExecutionPlan, PlanStep, validate_plan
from .runner import run_filtered_command
from .verify import (
    detect_verify_command,
    extract_top_errors,
    format_unified_diff,
    is_project_wide_verify,
    parse_error_location,
    verify_candidate,
)

_CTX_LINE_RE = re.compile(r"^L?(\d+)(?:-L?(\d+))?$", re.IGNORECASE)


@dataclass
class StepResult:
    id: str
    action: str
    status: str  # done | failed | skipped
    file: str | None = None
    duration_sec: float = 0.0
    repairs_used: int = 0
    verify_passed: bool | None = None
    detail: str = ""
    errors: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "id": self.id,
            "action": self.action,
            "status": self.status,
            "durationSec": round(self.duration_sec, 3),
        }
        if self.file is not None:
            out["file"] = self.file
        if self.repairs_used:
            out["repairsUsed"] = self.repairs_used
        if self.verify_passed is not None:
            out["verifyPassed"] = self.verify_passed
        if self.detail:
            out["detail"] = self.detail
        if self.errors:
            out["errors"] = list(self.errors)
        return out


@dataclass
class RunReport:
    run_id: str
    goal: str
    project: str
    status: str  # completed | partial | failed
    dry_run: bool
    rolled_back: bool
    duration_sec: float
    steps: list[StepResult]
    files_changed: list[dict[str, Any]]
    final_verify: dict[str, Any] | None
    local_tokens: dict[str, int]
    est_remote_tokens_saved: dict[str, int]
    diff_path: str
    report_path: str
    state_path: str
    errors: list[str] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {
            "runId": self.run_id,
            "goal": self.goal,
            "project": self.project,
            "status": self.status,
            "dryRun": self.dry_run,
            "rolledBack": self.rolled_back,
            "durationSec": round(self.duration_sec, 3),
            "steps": [s.to_dict() for s in self.steps],
            "filesChanged": self.files_changed,
            "finalVerify": self.final_verify,
            "localTokens": self.local_tokens,
            "estRemoteTokensSaved": self.est_remote_tokens_saved,
            "diffPath": self.diff_path,
            "reportPath": self.report_path,
            "statePath": self.state_path,
            "errors": self.errors,
        }

    def format_summary(self) -> str:
        done_count = sum(1 for s in self.steps if s.status == "done")
        lines = [
            f"Run {self.run_id}: {self.status.upper()} ({done_count}/{len(self.steps)} steps, {self.duration_sec:.2f}s)",
            f"Goal: {self.goal}",
        ]
        if self.dry_run:
            lines.append("Mode: dry-run (workspace restored)")
        elif self.rolled_back:
            lines.append("Rollback: workspace restored to pre-run state")

        for s in self.steps:
            target = f" [{s.file}]" if s.file else ""
            rep = f" (repairs: {s.repairs_used})" if s.repairs_used else ""
            detail = f" — {s.detail}" if s.detail else ""
            lines.append(f"  - {s.id} ({s.action}{target}): {s.status}{rep}{detail}")

        if self.files_changed:
            fc = ", ".join(f"{f['relPath']} (+{f['added']}/-{f['removed']})" for f in self.files_changed)
            lines.append(f"Files: {fc}")
        if self.final_verify is not None:
            fv_ok = "PASS" if self.final_verify.get("passed") else "FAIL"
            lines.append(f"Final verify ({self.final_verify.get('command', '')}): {fv_ok}")
        if self.errors:
            lines.append("Errors: " + "; ".join(self.errors[:3]))

        lt = self.local_tokens
        rt = self.est_remote_tokens_saved
        lines.append(
            f"Tokens: local {lt.get('prompt', 0)} in / {lt.get('output', 0)} out ({lt.get('calls', 0)} calls); "
            f"est. remote saved ~{rt.get('savedTokens', 0)} tok ({rt.get('savingsPct', 0)}%)"
        )
        lines.append(f"Report: {self.report_path}")
        return "\n".join(lines)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def runs_root(project_root: Path, cache_base: Path | None = None) -> Path:
    return project_cache_dir(project_root, cache_base) / "runs"


def make_run_id() -> str:
    return datetime.now().strftime("%Y%m%d-%H%M%S-%f")[:20]


def _resolve_run_dir(project_root: Path, run_id: str, cache_base: Path | None = None) -> Path:
    base = runs_root(project_root, cache_base)
    if run_id == "latest":
        runs = list_runs(project_root, cache_base=cache_base)
        if not runs:
            raise FileNotFoundError(f"No runs recorded for {project_root}")
        return base / str(runs[0]["runId"])
    run_dir = base / run_id
    if not run_dir.is_dir():
        raise FileNotFoundError(f"Run '{run_id}' not found under {base}")
    return run_dir


def _atomic_write_json(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    tmp.replace(path)


class _BackupStore:
    """Persist pre-run snapshots of touched files for atomic rollback and unified diff generation."""

    def __init__(self, project_root: Path, run_dir: Path) -> None:
        self.project_root = project_root.resolve()
        self.run_dir = run_dir
        self.backups_dir = run_dir / "backups"
        self.meta_path = run_dir / "backups.json"
        self.entries: dict[str, dict[str, Any]] = {}
        if self.meta_path.is_file():
            try:
                loaded = json.loads(self.meta_path.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    self.entries = loaded
            except json.JSONDecodeError:
                self.entries = {}

    def _norm_rel(self, rel_path: str) -> tuple[str, Path]:
        p = Path(rel_path)
        target = p.resolve() if p.is_absolute() else (self.project_root / p).resolve()
        if not target.is_relative_to(self.project_root):
            raise ValueError(f"Path escapes project root: {rel_path}")
        return target.relative_to(self.project_root).as_posix(), target

    def snapshot(self, rel_path: str) -> tuple[str, Path]:
        norm_rel, target = self._norm_rel(rel_path)
        if norm_rel in self.entries:
            return norm_rel, target

        self.backups_dir.mkdir(parents=True, exist_ok=True)
        idx = len(self.entries) + 1
        existed = target.is_file()
        bak_name: str | None = None
        if existed:
            bak_name = f"{idx:03d}.bak"
            (self.backups_dir / bak_name).write_bytes(target.read_bytes())

        self.entries[norm_rel] = {
            "existed": existed,
            "backupFile": bak_name,
        }
        _atomic_write_json(self.meta_path, self.entries)
        return norm_rel, target

    def original_text(self, norm_rel: str) -> str:
        info = self.entries.get(norm_rel)
        if not info or not info.get("existed") or not info.get("backupFile"):
            return ""
        bak_path = self.backups_dir / str(info["backupFile"])
        return bak_path.read_text(encoding="utf-8", errors="replace") if bak_path.is_file() else ""

    def touched_rel_paths(self) -> list[str]:
        return list(self.entries.keys())


def rollback_run(project_root: Path, run_id: str, cache_base: Path | None = None) -> dict[str, Any]:
    """Restore every file touched by `run_id` (or `latest`) to its pre-run state."""
    root = project_root.resolve()
    run_dir = _resolve_run_dir(root, run_id, cache_base=cache_base)
    meta_path = run_dir / "backups.json"
    if not meta_path.is_file():
        return {"runId": run_dir.name, "restoredFiles": [], "deletedFiles": []}

    entries = json.loads(meta_path.read_text(encoding="utf-8"))
    backups_dir = run_dir / "backups"
    restored: list[str] = []
    deleted: list[str] = []

    for norm_rel, info in entries.items():
        target = (root / norm_rel).resolve()
        if not target.is_relative_to(root):
            continue
        if info.get("existed"):
            bak_file = info.get("backupFile")
            if bak_file and (backups_dir / str(bak_file)).is_file():
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes((backups_dir / str(bak_file)).read_bytes())
                restored.append(norm_rel)
        else:
            if target.is_file():
                target.unlink()
                deleted.append(norm_rel)

    return {"runId": run_dir.name, "restoredFiles": restored, "deletedFiles": deleted}


def list_runs(project_root: Path, cache_base: Path | None = None) -> list[dict[str, Any]]:
    """List recent runs under `.andare/v2/<project>/runs/`, newest first."""
    base = runs_root(project_root.resolve(), cache_base)
    if not base.is_dir():
        return []
    items: list[dict[str, Any]] = []
    for entry in sorted(base.iterdir(), key=lambda p: p.name, reverse=True):
        if not entry.is_dir():
            continue
        state_file = entry / "state.json"
        report_file = entry / "report.json"
        payload: dict[str, Any] | None = None
        if report_file.is_file():
            try:
                payload = json.loads(report_file.read_text(encoding="utf-8"))
            except json.JSONDecodeError:
                payload = None
        if payload is None and state_file.is_file():
            try:
                payload = json.loads(state_file.read_text(encoding="utf-8"))
            except json.JSONDecodeError:
                payload = None
        if payload is not None:
            items.append(
                {
                    "runId": entry.name,
                    "status": payload.get("status", "unknown"),
                    "goal": payload.get("goal", ""),
                    "updatedAt": payload.get("updatedAt") or payload.get("startedAt") or "",
                    "dryRun": bool(payload.get("dryRun", False)),
                }
            )
    return items


def load_run_report(project_root: Path, run_id: str = "latest", cache_base: Path | None = None) -> dict[str, Any]:
    """Load `report.json` (or live `state.json` if still running) for a run."""
    run_dir = _resolve_run_dir(project_root.resolve(), run_id, cache_base=cache_base)
    report_path = run_dir / "report.json"
    if report_path.is_file():
        return json.loads(report_path.read_text(encoding="utf-8"))
    state_path = run_dir / "state.json"
    if state_path.is_file():
        return json.loads(state_path.read_text(encoding="utf-8"))
    raise FileNotFoundError(f"No state or report found in {run_dir}")


def pack_step_context(
    project_root: Path,
    context_refs: list[str],
    *,
    max_chars: int = 6000,
) -> str:
    """Deterministically pack file/symbol/line-range snippets referenced by a plan step."""
    if not context_refs:
        return ""
    root = project_root.resolve()
    chunks: list[str] = []
    used = 0

    for ref in context_refs:
        raw = ref.strip()
        if not raw:
            continue
        rel_part = raw
        sym_part = ""
        start_ln: int | None = None
        end_ln: int | None = None

        if "#" in raw:
            rel_part, sym_part = raw.split("#", 1)
        elif ":" in raw:
            rel_part, tail = raw.rsplit(":", 1)
            m = _CTX_LINE_RE.match(tail.strip())
            if m:
                start_ln = int(m.group(1))
                end_ln = int(m.group(2)) if m.group(2) else (start_ln + 79)
            else:
                sym_part = tail.strip()

        rel_part = rel_part.strip()
        try:
            if sym_part or start_ln is not None:
                res = read_symbol(
                    root,
                    rel_part,
                    symbol=sym_part,
                    start_line=start_ln,
                    end_line=end_ln,
                    context_lines=2,
                    max_lines=100,
                )
                block = f"--- {res['relPath']} ({res['symbol']} L{res['startLine']}-L{res['endLine']}) ---\n{res['code']}"
            else:
                target = (root / rel_part).resolve()
                if not target.is_relative_to(root) or not target.is_file():
                    continue
                norm_rel = target.relative_to(root).as_posix()
                text = target.read_text(encoding="utf-8", errors="replace").replace("\r\n", "\n")
                lines = text.splitlines()
                cap = min(len(lines), 100)
                numbered = "\n".join(f"{ln:4d}: {lines[ln - 1]}" for ln in range(1, cap + 1))
                suffix = f"\n... ({len(lines) - cap} more lines)" if len(lines) > cap else ""
                block = f"--- {norm_rel} (L1-L{cap}/{len(lines)}) ---\n{numbered}{suffix}"
        except Exception:
            continue

        remaining = max_chars - used
        if remaining <= 80:
            break
        if len(block) > remaining:
            block = block[: remaining - 18] + "\n... (truncated)"
        chunks.append(block)
        used += len(block) + 2

    return "\n\n".join(chunks)


def _step_verify_cmd(
    project_root: Path,
    step: PlanStep,
    rel_path: str,
    plan_verify_cmd: str | None,
    code_step_count: int,
    no_verify: bool,
) -> list[str] | None:
    if step.verify_cmd:
        if step.verify_cmd.strip().lower() in ("none", "skip", "false"):
            return None
        return shlex.split(step.verify_cmd)
    if no_verify or step.defer_verify:
        return None
    auto_cmd = detect_verify_command(project_root, rel_path)
    if auto_cmd is None:
        return None
    if (plan_verify_cmd or code_step_count > 1) and is_project_wide_verify(auto_cmd):
        return None
    return auto_cmd


def _compute_files_changed(
    project_root: Path,
    backups: _BackupStore,
) -> tuple[list[dict[str, Any]], str]:
    files_changed: list[dict[str, Any]] = []
    diffs: list[str] = []
    for norm_rel in backups.touched_rel_paths():
        info = backups.entries[norm_rel]
        existed_before = bool(info.get("existed"))
        orig_text = backups.original_text(norm_rel)
        cur_path = project_root / norm_rel
        exists_now = cur_path.is_file()
        cur_text = cur_path.read_text(encoding="utf-8", errors="replace") if exists_now else ""

        if existed_before and not exists_now:
            status = "deleted"
        elif not existed_before and exists_now:
            status = "created"
        elif cur_text != orig_text:
            status = "modified"
        else:
            continue

        diff = format_unified_diff(norm_rel, orig_text, cur_text)
        added = 0
        removed = 0
        for ln in diff.splitlines():
            if ln.startswith("+++") or ln.startswith("---"):
                continue
            if ln.startswith("+"):
                added += 1
            elif ln.startswith("-"):
                removed += 1
        files_changed.append(
            {
                "relPath": norm_rel,
                "status": status,
                "added": added,
                "removed": removed,
                "origChars": len(orig_text),
            }
        )
        if diff:
            diffs.append(diff)
    return files_changed, "\n".join(diffs)


def _estimate_remote_savings(
    plan: ExecutionPlan,
    files_changed: list[dict[str, Any]],
    step_results: list[StepResult],
    final_verify: dict[str, Any] | None,
    compact_report_dict: dict[str, Any],
) -> dict[str, int]:
    """Conservatively estimate remote tokens saved vs remote reading/editing/build loops."""
    touched_chars = sum(int(f.get("origChars") or 0) for f in files_changed)
    # Count ~1,600 chars per non-empty step for baseline remote exploration + tool-call turns + build logs
    baseline_chars = touched_chars + (len(step_results) * 1600)
    if final_verify is not None:
        baseline_chars += max(1200, int(final_verify.get("rawChars") or 0))
    # Ensure baseline reflects at least reading edited/created output when files were greenfield
    created_or_edited_chars = sum((int(f.get("added") or 0) * 40) for f in files_changed)
    baseline_chars = max(baseline_chars, touched_chars + created_or_edited_chars + 1200)

    plan_chars = len(json.dumps(plan.to_dict()))
    report_chars = len(json.dumps(compact_report_dict))
    remote_chars = plan_chars + report_chars

    baseline_tok = max(1, baseline_chars // 4)
    remote_tok = max(1, remote_chars // 4)
    saved_tok = max(0, baseline_tok - remote_tok)
    pct = int(round((saved_tok / baseline_tok) * 100)) if baseline_tok > 0 else 0
    return {
        "baselineTokens": baseline_tok,
        "remoteTokens": remote_tok,
        "savedTokens": saved_tok,
        "savingsPct": max(0, min(100, pct)),
    }


def _infer_touched_culprit(
    project_root: Path,
    err_loc: tuple[str, int] | None,
    fv_errors: list[str],
    touched: list[str],
    edited_files: list[str],
) -> tuple[str, list[str], int | None] | None:
    """Resolve which touched implementation file caused a failing test/build, plus extra context refs."""
    if not touched:
        return None
    for line in fv_errors:
        loc = parse_error_location([line], project_root)
        if loc and loc[0] in touched:
            return loc[0], [], loc[1]
    if err_loc and err_loc[0] in touched:
        return err_loc[0], [], err_loc[1]

    candidates = edited_files or touched
    haystack_parts = list(fv_errors)
    extra_refs: list[str] = []
    if err_loc:
        err_file, err_ln = err_loc
        extra_refs.append(f"{err_file}:L{max(1, err_ln - 15)}-L{err_ln + 15}")
        fpath = (project_root / err_file).resolve()
        if fpath.is_file():
            haystack_parts.append(fpath.read_text(encoding="utf-8", errors="replace")[:4000])
    haystack = "\n".join(haystack_parts).lower()

    best_rel: str | None = None
    best_score = -1
    for rel in candidates:
        stem = Path(rel).stem.lower()
        dotted = rel.rsplit(".", 1)[0].replace("/", ".").lower()
        score = 0
        if dotted and dotted in haystack:
            score += 3
        if rel.lower() in haystack:
            score += 3
        if stem and len(stem) >= 3 and stem in haystack:
            score += 1
        if score > best_score:
            best_score = score
            best_rel = rel

    if best_rel is None:
        best_rel = candidates[-1]
    return best_rel, extra_refs, None


def _repair_touched_file_from_final_verify(
    project_root: Path,
    rel_path: str,
    err_line: int | None,
    errors: list[str],
    goal: str,
    touched_files: list[str],
    extra_ctx_refs: list[str],
    last_window: TargetWindow | None,
    client: OllamaClient,
    coder_model: str,
    verify_cmd: list[str],
    max_repairs: int,
    metrics: list[ChatResult],
    trace: list[str],
    log: Callable[[str], None],
) -> tuple[bool, list[str], int]:
    """Repair a modified/created file flagged by final project-wide verification."""
    target_path = (project_root / rel_path).resolve()
    if not target_path.is_file():
        return False, errors, 0

    original = target_path.read_text(encoding="utf-8", errors="replace")
    lines, _ = _split_lines(original)
    total = max(1, len(lines))
    other_refs = list(extra_ctx_refs) + [f for f in touched_files if f != rel_path][:3]
    extra_ctx = pack_step_context(project_root, other_refs, max_chars=3500)

    if total <= 140:
        target = TargetWindow(rel_path, target_path, 1, total)
        mode = "rewrite"
    elif last_window is not None:
        s = max(1, last_window.start_line - 5)
        e = min(total, last_window.end_line + 5)
        target = TargetWindow(rel_path, target_path, s, e)
        mode = "replace_window" if (e - s + 1) <= 70 else "patch"
    else:
        anchor_ln = err_line if err_line is not None else max(1, total - 40)
        s = max(1, anchor_ln - 30)
        e = min(total, s + 74)
        target = TargetWindow(rel_path, target_path, s, e)
        mode = "patch"

    ok, candidate, new_errors, used = run_edit_with_repairs(
        project_root,
        f"Fix verification failure while accomplishing goal: {goal}\nErrors:\n" + "\n".join(errors[:5]),
        target,
        original,
        client,
        coder_model,
        trace,
        verify_cmd=verify_cmd,
        extra_context=extra_ctx,
        max_repairs=max_repairs,
        mode=mode,
        metrics=metrics,
        log=log,
    )
    if ok:
        target_path.write_text(candidate, encoding="utf-8")
    return ok, new_errors, used


def execute_plan(
    plan: ExecutionPlan,
    client: OllamaClient,
    *,
    coder_model: str = DEFAULT_CODER_MODEL,
    locator_model: str = DEFAULT_LOCATOR_MODEL,
    scout_model: str = DEFAULT_SCOUT_MODEL,
    dry_run: bool = False,
    rollback_on_fail: bool | None = None,
    continue_on_error: bool | None = None,
    max_repairs: int | None = None,
    no_verify: bool = False,
    resume_run_id: str | None = None,
    run_id: str | None = None,
    cache_base: Path | None = None,
    log: Callable[[str], None] = print,
) -> RunReport:
    """Execute a validated ExecutionPlan autonomously and return a compact RunReport."""
    val_errors = validate_plan(plan)
    if val_errors:
        raise ValueError("Invalid plan: " + "; ".join(val_errors))

    root = plan.project.resolve()
    eff_rollback = plan.rollback_on_fail if rollback_on_fail is None else bool(rollback_on_fail)
    eff_continue = plan.continue_on_error if continue_on_error is None else bool(continue_on_error)
    eff_repairs = plan.max_repairs if max_repairs is None else max(0, int(max_repairs))

    if resume_run_id:
        run_dir = _resolve_run_dir(root, resume_run_id, cache_base=cache_base)
        eff_run_id = run_dir.name
    else:
        eff_run_id = run_id or make_run_id()
        run_dir = runs_root(root, cache_base=cache_base) / eff_run_id
        run_dir.mkdir(parents=True, exist_ok=True)

    state_path = run_dir / "state.json"
    plan_path = run_dir / "plan.json"
    diff_path = run_dir / "patch.diff"
    report_json_path = run_dir / "report.json"
    report_md_path = run_dir / "report.md"

    _atomic_write_json(plan_path, plan.to_dict())
    backups = _BackupStore(root, run_dir)

    prior_done: dict[str, StepResult] = {}
    if resume_run_id and state_path.is_file():
        try:
            prev_state = json.loads(state_path.read_text(encoding="utf-8"))
            for raw_st in prev_state.get("steps") or []:
                if isinstance(raw_st, dict) and raw_st.get("status") == "done":
                    prior_done[str(raw_st["id"])] = StepResult(
                        id=str(raw_st["id"]),
                        action=str(raw_st.get("action") or "edit"),
                        status="done",
                        file=raw_st.get("file"),
                        duration_sec=float(raw_st.get("durationSec") or 0.0),
                        repairs_used=int(raw_st.get("repairsUsed") or 0),
                        verify_passed=raw_st.get("verifyPassed"),
                        detail="resumed (already done)",
                    )
        except json.JSONDecodeError:
            pass

    t0 = time.monotonic()
    started_at = _utc_now()
    metrics: list[ChatResult] = []
    trace: list[str] = [f"# Andare Plan Execution ({eff_run_id})", f"- Goal: {plan.goal}", ""]
    step_results: list[StepResult] = []
    run_errors: list[str] = []
    cached_index = None
    last_edit_windows: dict[str, TargetWindow] = {}
    edited_files: list[str] = []

    code_step_count = sum(1 for s in plan.steps if s.action in ("edit", "replace", "create"))
    step_status_map: dict[str, dict[str, Any]] = {
        s.id: (prior_done[s.id].to_dict() if s.id in prior_done else {"id": s.id, "action": s.action, "status": "pending"})
        for s in plan.steps
    }

    def _save_state(status: str, current_step: str | None) -> None:
        _atomic_write_json(
            state_path,
            {
                "runId": eff_run_id,
                "goal": plan.goal,
                "project": str(root),
                "status": status,
                "pid": os.getpid(),
                "dryRun": dry_run,
                "currentStep": current_step,
                "startedAt": started_at,
                "updatedAt": _utc_now(),
                "steps": [step_status_map[s.id] for s in plan.steps],
            },
        )

    _save_state("running", plan.steps[0].id if plan.steps else None)
    aborted = False
    rolled_back = False
    final_verify: dict[str, Any] | None = None

    try:
        for step in plan.steps:
            if step.id in prior_done:
                res = prior_done[step.id]
                step_results.append(res)
                log(f"[{step.id}] skipping (already done)")
                continue

            if aborted:
                res = StepResult(
                    id=step.id,
                    action=step.action,
                    status="skipped",
                    file=step.file,
                    detail="skipped after previous failure",
                )
                step_results.append(res)
                continue

            _save_state("running", step.id)
            st0 = time.monotonic()
            log(f"[{step.id}] {step.action}" + (f" {step.file}" if step.file else "") + "...")

            try:
                if step.action == "command":
                    if dry_run:
                        res = StepResult(
                            id=step.id,
                            action="command",
                            status="skipped",
                            duration_sec=time.monotonic() - st0,
                            detail="skipped in dry-run",
                        )
                    else:
                        cmd_cwd = (root / step.cwd).resolve() if step.cwd else root
                        cmd_out = run_filtered_command(
                            cmd_cwd,
                            step.command or "",
                            timeout_sec=step.timeout_sec,
                            logs_dir=run_dir / "cmd-logs",
                        )
                        passed = int(cmd_out.get("exitCode", 1)) == int(step.expect_exit)
                        if passed:
                            res = StepResult(
                                id=step.id,
                                action="command",
                                status="done",
                                duration_sec=time.monotonic() - st0,
                                verify_passed=True,
                                detail=f"exit {cmd_out['exitCode']}",
                            )
                        else:
                            raw_err = cmd_out.get("highlights") or cmd_out.get("tail")
                            errs = (
                                [e for e in raw_err if e][:5]
                                if raw_err
                                else extract_top_errors(str(cmd_out.get("output") or ""), limit=5)
                            )
                            res = StepResult(
                                id=step.id,
                                action="command",
                                status="failed",
                                duration_sec=time.monotonic() - st0,
                                verify_passed=False,
                                detail=f"exit {cmd_out['exitCode']} (expected {step.expect_exit})",
                                errors=errs,
                            )

                elif step.action == "delete":
                    norm_rel, target_path = backups.snapshot(step.file or "")
                    if target_path.is_file():
                        target_path.unlink()
                        res = StepResult(
                            id=step.id,
                            action="delete",
                            status="done",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            detail="deleted",
                        )
                    elif step.missing_ok:
                        res = StepResult(
                            id=step.id,
                            action="delete",
                            status="done",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            detail="already absent",
                        )
                    else:
                        res = StepResult(
                            id=step.id,
                            action="delete",
                            status="failed",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            errors=[f"File not found: {norm_rel}"],
                        )

                elif step.action == "replace":
                    norm_rel, target_path = backups.snapshot(step.file or "")
                    if not target_path.is_file():
                        res = StepResult(
                            id=step.id,
                            action="replace",
                            status="failed",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            errors=[f"Target file does not exist: {norm_rel}"],
                        )
                    else:
                        original = target_path.read_text(encoding="utf-8", errors="replace")
                        candidate = apply_exact_replace(
                            original,
                            step.find or "",
                            step.replace or "",
                            replace_all=step.replace_all,
                        )
                        v_cmd = _step_verify_cmd(root, step, norm_rel, plan.verify_cmd, code_step_count, no_verify)
                        ok, errs = verify_candidate(root, target_path, original, candidate, v_cmd)
                        if ok:
                            target_path.write_text(candidate, encoding="utf-8")
                            res = StepResult(
                                id=step.id,
                                action="replace",
                                status="done",
                                file=norm_rel,
                                duration_sec=time.monotonic() - st0,
                                verify_passed=True if v_cmd else None,
                                detail="replaced" + (" (unchanged)" if candidate == original else ""),
                            )
                        else:
                            res = StepResult(
                                id=step.id,
                                action="replace",
                                status="failed",
                                file=norm_rel,
                                duration_sec=time.monotonic() - st0,
                                verify_passed=False,
                                errors=errs,
                            )

                elif step.action == "create":
                    norm_rel, target_path = backups.snapshot(step.file or "")
                    if target_path.exists() and not step.overwrite:
                        res = StepResult(
                            id=step.id,
                            action="create",
                            status="failed",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            errors=[f"File already exists (set overwrite=true): {norm_rel}"],
                        )
                    else:
                        orig_for_verify: str | None = (
                            target_path.read_text(encoding="utf-8", errors="replace") if target_path.is_file() else None
                        )
                        v_cmd = _step_verify_cmd(root, step, norm_rel, plan.verify_cmd, code_step_count, no_verify)
                        extra_ctx = pack_step_context(root, step.context)
                        repairs_used = 0
                        if step.content is not None:
                            candidate = step.content
                            ok, errs = verify_candidate(root, target_path, orig_for_verify, candidate, v_cmd)
                        else:
                            candidate = generate_new_file(
                                step.task or plan.goal,
                                norm_rel,
                                client,
                                coder_model,
                                trace,
                                extra_context=extra_ctx,
                                metrics=metrics,
                                log=log,
                            )
                            if not candidate.strip():
                                ok, errs = False, [f"Empty file output generated for {norm_rel}."]
                            else:
                                ok, errs = verify_candidate(root, target_path, orig_for_verify, candidate, v_cmd)
                                while not ok and repairs_used < eff_repairs:
                                    repairs_used += 1
                                    repaired = repair_new_file(
                                        step.task or plan.goal,
                                        norm_rel,
                                        candidate,
                                        errs,
                                        client,
                                        coder_model,
                                        trace,
                                        extra_context=extra_ctx,
                                        metrics=metrics,
                                        log=log,
                                    )
                                    if not repaired.strip():
                                        break
                                    candidate = repaired
                                    ok, errs = verify_candidate(root, target_path, orig_for_verify, candidate, v_cmd)

                        if ok:
                            target_path.parent.mkdir(parents=True, exist_ok=True)
                            target_path.write_text(candidate, encoding="utf-8")
                            if norm_rel not in edited_files:
                                edited_files.append(norm_rel)
                            res = StepResult(
                                id=step.id,
                                action="create",
                                status="done",
                                file=norm_rel,
                                duration_sec=time.monotonic() - st0,
                                repairs_used=repairs_used,
                                verify_passed=True if v_cmd else None,
                                detail="created",
                            )
                        else:
                            res = StepResult(
                                id=step.id,
                                action="create",
                                status="failed",
                                file=norm_rel,
                                duration_sec=time.monotonic() - st0,
                                repairs_used=repairs_used,
                                verify_passed=False,
                                errors=errs,
                            )

                else:  # step.action == "edit"
                    if not step.file and cached_index is None:
                        cached_index = build_or_load_index(root, client, scout_model, task=step.task or plan.goal, log=log)
                    target = resolve_target_window(
                        root,
                        rel_path=step.file,
                        symbol=step.symbol,
                        start_line=step.start_line,
                        end_line=step.end_line,
                        search_query=step.search,
                        task=step.task or plan.goal,
                        indexed=cached_index,
                        client=client,
                        scout_model=scout_model,
                        locator_model=locator_model,
                        trace=trace,
                        log=log,
                    )
                    norm_rel, target_path = backups.snapshot(target.rel_path)
                    last_edit_windows[norm_rel] = target
                    if norm_rel not in edited_files:
                        edited_files.append(norm_rel)
                    original = target_path.read_text(encoding="utf-8", errors="replace")
                    v_cmd = _step_verify_cmd(root, step, norm_rel, plan.verify_cmd, code_step_count, no_verify)
                    extra_ctx = pack_step_context(root, step.context)
                    eff_mode = step.mode
                    if eff_mode == "auto":
                        span = target.end_line - target.start_line + 1
                        eff_mode = "replace_window" if (step.symbol and span <= 60) else "patch"
                    ok, candidate, errs, repairs_used = run_edit_with_repairs(
                        root,
                        step.task or plan.goal,
                        target,
                        original,
                        client,
                        coder_model,
                        trace,
                        verify_cmd=v_cmd,
                        extra_context=extra_ctx,
                        max_repairs=eff_repairs,
                        mode=eff_mode,
                        metrics=metrics,
                        log=log,
                    )
                    if ok:
                        target_path.write_text(candidate, encoding="utf-8")
                        res = StepResult(
                            id=step.id,
                            action="edit",
                            status="done",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            repairs_used=repairs_used,
                            verify_passed=True if v_cmd else None,
                            detail=f"L{target.start_line}-L{target.end_line}",
                        )
                    else:
                        res = StepResult(
                            id=step.id,
                            action="edit",
                            status="failed",
                            file=norm_rel,
                            duration_sec=time.monotonic() - st0,
                            repairs_used=repairs_used,
                            verify_passed=False,
                            errors=errs,
                        )
            except Exception as exc:
                res = StepResult(
                    id=step.id,
                    action=step.action,
                    status="failed",
                    file=step.file,
                    duration_sec=time.monotonic() - st0,
                    errors=[str(exc)],
                )

            step_results.append(res)
            step_status_map[step.id] = res.to_dict()
            _save_state("running", step.id)
            if res.status == "failed":
                run_errors.extend(res.errors)
                if not eff_continue:
                    aborted = True

        # Final plan-level verification
        any_done = any(s.status == "done" for s in step_results)
        any_failed = any(s.status == "failed" for s in step_results)
        final_cmd_str = plan.verify_cmd
        if not no_verify and any_done and not (any_failed and not eff_continue):
            if not final_cmd_str:
                for rel in backups.touched_rel_paths():
                    detected = detect_verify_command(root, rel)
                    if detected and is_project_wide_verify(detected):
                        final_cmd_str = shlex.join(detected)
                        break

            if final_cmd_str and final_cmd_str.strip().lower() not in ("none", "skip"):
                log(f"[final-verify] {final_cmd_str}")
                fv_res = run_filtered_command(root, final_cmd_str, timeout_sec=180, logs_dir=run_dir / "cmd-logs")
                fv_passed = int(fv_res.get("exitCode", 1)) == 0
                if fv_passed:
                    fv_errors = []
                else:
                    raw_err = fv_res.get("highlights") or fv_res.get("tail")
                    fv_errors = (
                        [e for e in raw_err if e][:5]
                        if raw_err
                        else extract_top_errors(str(fv_res.get("output") or ""), limit=5)
                    )
                repairs_on_final = 0

                if not fv_passed and eff_repairs > 0:
                    err_loc = parse_error_location(fv_errors, root)
                    touched = backups.touched_rel_paths()
                    culprit = _infer_touched_culprit(root, err_loc, fv_errors, touched, edited_files)
                    if culprit is not None:
                        err_rel, extra_ctx_refs, direct_ln = culprit
                        err_ln = direct_ln if direct_ln is not None else (
                            err_loc[1] if (err_loc and err_loc[0] == err_rel) else None
                        )
                        log(f"[final-verify] repairing {err_rel}...")
                        rep_ok, rep_errs, used = _repair_touched_file_from_final_verify(
                            root,
                            err_rel,
                            err_ln,
                            fv_errors,
                            plan.goal,
                            touched,
                            extra_ctx_refs,
                            last_edit_windows.get(err_rel),
                            client,
                            coder_model,
                            shlex.split(final_cmd_str),
                            eff_repairs,
                            metrics,
                            trace,
                            log,
                        )
                        repairs_on_final = used + 1
                        if rep_ok:
                            fv_res = run_filtered_command(
                                root, final_cmd_str, timeout_sec=180, logs_dir=run_dir / "cmd-logs"
                            )
                            fv_passed = int(fv_res.get("exitCode", 1)) == 0
                            fv_errors = (
                                list(fv_res.get("highlights") or fv_res.get("tail") or []) if not fv_passed else []
                            )
                        elif rep_errs:
                            fv_errors = rep_errs

                final_verify = {
                    "command": final_cmd_str,
                    "passed": fv_passed,
                    "exitCode": fv_res.get("exitCode"),
                    "durationSec": fv_res.get("durationSec"),
                    "rawChars": fv_res.get("rawChars", 0),
                    "repairsUsed": repairs_on_final,
                    "highlights": fv_errors if not fv_passed else list(fv_res.get("highlights") or []),
                }
                if not fv_passed:
                    run_errors.extend(fv_errors or [f"Final verification failed: {final_cmd_str}"])

        files_changed, full_diff = _compute_files_changed(root, backups)
        diff_path.write_text(full_diff, encoding="utf-8")

        final_failed = final_verify is not None and not bool(final_verify.get("passed"))
        failed_count = sum(1 for s in step_results if s.status == "failed")
        done_count = sum(1 for s in step_results if s.status == "done")
        if failed_count == 0 and not final_failed and done_count > 0:
            overall_status = "completed"
        elif done_count > 0 and (failed_count > 0 or final_failed):
            overall_status = "partial"
        else:
            overall_status = "failed"
    finally:
        if dry_run or (eff_rollback and locals().get("overall_status", "failed") != "completed"):
            rollback_run(root, eff_run_id, cache_base=cache_base)
            rolled_back = True

    total_duration = time.monotonic() - t0
    local_tokens = {
        "prompt": sum(m.prompt_tokens for m in metrics),
        "output": sum(m.output_tokens for m in metrics),
        "calls": len(metrics),
    }

    prelim_report = RunReport(
        run_id=eff_run_id,
        goal=plan.goal,
        project=str(root),
        status=overall_status,
        dry_run=dry_run,
        rolled_back=rolled_back,
        duration_sec=total_duration,
        steps=step_results,
        files_changed=files_changed,
        final_verify=final_verify,
        local_tokens=local_tokens,
        est_remote_tokens_saved={"baselineTokens": 0, "remoteTokens": 0, "savedTokens": 0, "savingsPct": 0},
        diff_path=str(diff_path),
        report_path=str(report_json_path),
        state_path=str(state_path),
        errors=run_errors[:10],
    )
    prelim_report.est_remote_tokens_saved = _estimate_remote_savings(
        plan,
        files_changed,
        step_results,
        final_verify,
        prelim_report.to_dict(),
    )

    report_dict = prelim_report.to_dict()
    _atomic_write_json(report_json_path, report_dict)
    report_md_path.write_text(prelim_report.format_summary() + "\n", encoding="utf-8")
    _atomic_write_json(
        state_path,
        {
            "runId": eff_run_id,
            "goal": plan.goal,
            "project": str(root),
            "status": overall_status,
            "pid": os.getpid(),
            "dryRun": dry_run,
            "rolledBack": rolled_back,
            "currentStep": None,
            "startedAt": started_at,
            "updatedAt": _utc_now(),
            "steps": [step_status_map[s.id] for s in plan.steps],
            "reportPath": str(report_json_path),
        },
    )
    (run_dir / "trace.md").write_text("\n".join(trace) + "\n", encoding="utf-8")
    return prelim_report
