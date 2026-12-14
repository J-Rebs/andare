"""Plan schema, JSON/Markdown parsers, validator, and local outline-driven planner."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

from .ollama import DEFAULT_LOCATOR_MODEL, OllamaClient, parse_json_relaxed
from .outline import build_repo_outline

VALID_ACTIONS = ("edit", "replace", "create", "delete", "command")
VALID_MODES = ("auto", "patch", "rewrite", "replace_window")

_STEP_LINE_RE = re.compile(r"^\s*(?:[-*]\s*(?:\[[ xX]\]\s*)?|\d+[.)]\s+)(.+)$")
_TAG_RE = re.compile(r"^\[([a-zA-Z]+)(?:\s+([^\]]+))?\]\s*(.*)$")
_META_RE = re.compile(r"^\s*-\s*([A-Za-z][A-Za-z0-9_-]*)\s*:\s*(.+)$")
_SUB_KV_RE = re.compile(r"^\s+[-*]\s*([A-Za-z][A-Za-z0-9_-]*)\s*:\s*(.+)$")
_LINE_RANGE_RE = re.compile(r"^L?(\d+)(?:-L?(\d+))?$", re.IGNORECASE)


@dataclass
class PlanStep:
    id: str
    action: str
    file: str | None = None
    task: str | None = None
    symbol: str | None = None
    start_line: int | None = None
    end_line: int | None = None
    search: str | None = None
    mode: str = "auto"
    find: str | None = None
    replace: str | None = None
    replace_all: bool = False
    content: str | None = None
    overwrite: bool = False
    missing_ok: bool = True
    command: str | None = None
    cwd: str | None = None
    expect_exit: int = 0
    timeout_sec: int = 120
    context: list[str] = field(default_factory=list)
    verify_cmd: str | None = None
    defer_verify: bool = False

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {"id": self.id, "action": self.action}
        if self.file is not None:
            out["file"] = self.file
        if self.task is not None:
            out["task"] = self.task
        if self.symbol is not None:
            out["symbol"] = self.symbol
        if self.start_line is not None:
            out["startLine"] = self.start_line
        if self.end_line is not None:
            out["endLine"] = self.end_line
        if self.search is not None:
            out["search"] = self.search
        if self.mode != "auto":
            out["mode"] = self.mode
        if self.find is not None:
            out["find"] = self.find
        if self.replace is not None:
            out["replace"] = self.replace
        if self.replace_all:
            out["replaceAll"] = True
        if self.content is not None:
            out["content"] = self.content
        if self.overwrite:
            out["overwrite"] = True
        if not self.missing_ok:
            out["missingOk"] = False
        if self.command is not None:
            out["command"] = self.command
        if self.cwd is not None:
            out["cwd"] = self.cwd
        if self.expect_exit != 0:
            out["expectExit"] = self.expect_exit
        if self.timeout_sec != 120:
            out["timeoutSec"] = self.timeout_sec
        if self.context:
            out["context"] = list(self.context)
        if self.verify_cmd is not None:
            out["verifyCmd"] = self.verify_cmd
        if self.defer_verify:
            out["deferVerify"] = True
        return out


@dataclass
class ExecutionPlan:
    goal: str
    project: Path
    steps: list[PlanStep]
    verify_cmd: str | None = None
    max_repairs: int = 2
    rollback_on_fail: bool = False
    continue_on_error: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "goal": self.goal,
            "project": str(self.project),
            "verifyCmd": self.verify_cmd,
            "maxRepairs": self.max_repairs,
            "rollbackOnFail": self.rollback_on_fail,
            "continueOnError": self.continue_on_error,
            "steps": [s.to_dict() for s in self.steps],
        }


def _parse_bool(value: Any, default: bool = False) -> bool:
    if isinstance(value, bool):
        return value
    if value is None:
        return default
    if isinstance(value, (int, float)):
        return bool(value)
    text = str(value).strip().lower()
    if text in ("true", "yes", "1", "on"):
        return True
    if text in ("false", "no", "0", "off"):
        return False
    return default


def _parse_int(value: Any, default: int | None = None) -> int | None:
    if value is None or value == "":
        return default
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def _parse_target_spec(spec: str) -> tuple[str | None, str | None, int | None, int | None]:
    """Parse `path/to/file.py#Symbol` or `path/to/file.py:L10-L40` into components."""
    raw = spec.strip()
    if not raw:
        return None, None, None, None
    if "#" in raw:
        fpath, sym = raw.split("#", 1)
        return fpath.strip() or None, sym.strip() or None, None, None
    if ":" in raw:
        fpath, tail = raw.rsplit(":", 1)
        m = _LINE_RANGE_RE.match(tail.strip())
        if m:
            s_ln = int(m.group(1))
            e_ln = int(m.group(2)) if m.group(2) else None
            return fpath.strip() or None, None, s_ln, e_ln
        return fpath.strip() or None, tail.strip() or None, None, None
    return raw, None, None, None


def _context_file_part(ref: str) -> str:
    raw = ref.strip()
    if "#" in raw:
        return raw.split("#", 1)[0].strip()
    if ":" in raw:
        return raw.rsplit(":", 1)[0].strip()
    return raw


def _step_from_dict(raw: dict[str, Any], idx: int) -> PlanStep:
    action = str(raw.get("action") or "edit").strip().lower()
    step_id = str(raw.get("id") or f"step-{idx}")
    ctx_raw = raw.get("context") or []
    if isinstance(ctx_raw, str):
        context = [c.strip() for c in ctx_raw.split(",") if c.strip()]
    elif isinstance(ctx_raw, list):
        context = [str(c).strip() for c in ctx_raw if str(c).strip()]
    else:
        context = []

    raw_file = raw.get("file")
    parsed_file = str(raw_file).strip() if raw_file is not None and str(raw_file).strip() else None
    symbol = str(raw["symbol"]).strip() if raw.get("symbol") else None
    start_line = _parse_int(raw.get("startLine", raw.get("start_line")))
    end_line = _parse_int(raw.get("endLine", raw.get("end_line")))

    if parsed_file and ("#" in parsed_file or ":" in parsed_file):
        f_part, sym_part, s_part, e_part = _parse_target_spec(parsed_file)
        parsed_file = f_part
        symbol = symbol or sym_part
        start_line = start_line if start_line is not None else s_part
        end_line = end_line if end_line is not None else e_part

    mode = str(raw.get("mode") or "auto").strip().lower()
    if mode not in VALID_MODES:
        mode = "auto"

    return PlanStep(
        id=step_id,
        action=action,
        file=parsed_file,
        task=str(raw["task"]) if raw.get("task") is not None else None,
        symbol=symbol,
        start_line=start_line,
        end_line=end_line,
        search=str(raw["search"]) if raw.get("search") is not None else None,
        mode=mode,
        find=str(raw["find"]) if raw.get("find") is not None else None,
        replace=str(raw["replace"]) if raw.get("replace") is not None else None,
        replace_all=_parse_bool(raw.get("replaceAll", raw.get("replace_all")), False),
        content=str(raw["content"]) if raw.get("content") is not None else None,
        overwrite=_parse_bool(raw.get("overwrite"), False),
        missing_ok=_parse_bool(raw.get("missingOk", raw.get("missing_ok")), True),
        command=str(raw["command"]) if raw.get("command") is not None else None,
        cwd=str(raw["cwd"]) if raw.get("cwd") is not None else None,
        expect_exit=_parse_int(raw.get("expectExit", raw.get("expect_exit")), 0) or 0,
        timeout_sec=_parse_int(raw.get("timeoutSec", raw.get("timeout_sec")), 120) or 120,
        context=context,
        verify_cmd=str(raw["verifyCmd"]) if raw.get("verifyCmd", raw.get("verify_cmd")) is not None else None,
        defer_verify=_parse_bool(raw.get("deferVerify", raw.get("defer_verify")), False),
    )


def _parse_json_plan(text: str, default_project: Path | None = None) -> ExecutionPlan:
    data = json.loads(text)
    if not isinstance(data, dict):
        raise ValueError("JSON plan root must be an object.")
    raw_proj = data.get("project")
    project = Path(str(raw_proj)).resolve() if raw_proj else (default_project.resolve() if default_project else Path.cwd().resolve())
    goal = str(data.get("goal") or "Execute local coding plan").strip()
    raw_steps = data.get("steps")
    if not isinstance(raw_steps, list):
        raise ValueError("JSON plan must include a 'steps' array.")

    steps: list[PlanStep] = []
    for idx, item in enumerate(raw_steps, start=1):
        if not isinstance(item, dict):
            raise ValueError(f"Step {idx} must be a JSON object.")
        steps.append(_step_from_dict(item, idx))

    verify_cmd = data.get("verifyCmd", data.get("verify_cmd"))
    return ExecutionPlan(
        goal=goal,
        project=project,
        steps=steps,
        verify_cmd=str(verify_cmd).strip() if verify_cmd else None,
        max_repairs=_parse_int(data.get("maxRepairs", data.get("max_repairs")), 2) or 0,
        rollback_on_fail=_parse_bool(data.get("rollbackOnFail", data.get("rollback_on_fail")), False),
        continue_on_error=_parse_bool(data.get("continueOnError", data.get("continue_on_error")), False),
    )


def _parse_markdown_plan(text: str, default_project: Path | None = None) -> ExecutionPlan:
    goal = ""
    project = default_project.resolve() if default_project else Path.cwd().resolve()
    verify_cmd: str | None = None
    max_repairs = 2
    rollback_on_fail = False
    continue_on_error = False
    steps: list[PlanStep] = []
    current_step: PlanStep | None = None

    for raw_line in text.replace("\r\n", "\n").splitlines():
        stripped = raw_line.strip()
        if not stripped:
            continue

        if stripped.startswith("#"):
            heading = stripped.lstrip("#").strip()
            if heading.lower().startswith("goal:"):
                goal = heading.split(":", 1)[1].strip()
            elif not goal:
                goal = heading
            continue

        # Indented sub-bullets belong to current_step
        sub_m = _SUB_KV_RE.match(raw_line)
        if sub_m and current_step is not None:
            k = sub_m.group(1).strip().lower().replace("_", "-")
            v = sub_m.group(2).strip()
            if k == "context":
                for ref in v.split(","):
                    cleaned = ref.strip().strip("`")
                    if cleaned:
                        current_step.context.append(cleaned)
            elif k in ("verify", "verify-cmd"):
                current_step.verify_cmd = v.strip("`")
            elif k == "mode":
                mode_val = v.lower()
                if mode_val in VALID_MODES:
                    current_step.mode = mode_val
            elif k == "defer-verify":
                current_step.defer_verify = _parse_bool(v, True)
            elif k == "search":
                current_step.search = v.strip("`")
            elif k == "symbol":
                current_step.symbol = v.strip("`")
            elif k == "lines":
                m_rng = _LINE_RANGE_RE.match(v)
                if m_rng:
                    current_step.start_line = int(m_rng.group(1))
                    if m_rng.group(2):
                        current_step.end_line = int(m_rng.group(2))
            elif k == "overwrite":
                current_step.overwrite = _parse_bool(v, True)
            elif k == "expect-exit":
                current_step.expect_exit = _parse_int(v, 0) or 0
            elif k == "timeout":
                current_step.timeout_sec = _parse_int(v, 120) or 120
            elif k == "cwd":
                current_step.cwd = v.strip("`")
            continue

        # Top-level metadata bullets before any step
        if current_step is None:
            meta_m = _META_RE.match(raw_line)
            if meta_m:
                mk = meta_m.group(1).strip().lower().replace("_", "-")
                mv = meta_m.group(2).strip().strip("`")
                if mk == "project":
                    project = Path(mv).resolve()
                    continue
                if mk in ("verify", "verify-cmd"):
                    verify_cmd = mv
                    continue
                if mk == "max-repairs":
                    parsed_mr = _parse_int(mv, 2)
                    max_repairs = 2 if parsed_mr is None else max(0, parsed_mr)
                    continue
                if mk == "rollback-on-fail":
                    rollback_on_fail = _parse_bool(mv, False)
                    continue
                if mk == "continue-on-error":
                    continue_on_error = _parse_bool(mv, False)
                    continue

        step_m = _STEP_LINE_RE.match(raw_line)
        if step_m:
            body = step_m.group(1).strip()
            step_idx = len(steps) + 1
            tag_m = _TAG_RE.match(body)
            if tag_m:
                action = tag_m.group(1).strip().lower()
                arg_spec = (tag_m.group(2) or "").strip()
                rest = tag_m.group(3).strip()
                if action in ("edit", "replace", "create", "delete"):
                    fpath, sym, s_ln, e_ln = _parse_target_spec(arg_spec)
                    step = PlanStep(
                        id=f"step-{step_idx}",
                        action=action,
                        file=fpath,
                        task=rest or None,
                        symbol=sym,
                        start_line=s_ln,
                        end_line=e_ln,
                    )
                elif action == "command":
                    cmd_text = rest or arg_spec
                    step = PlanStep(
                        id=f"step-{step_idx}",
                        action="command",
                        command=cmd_text.strip("`") if cmd_text else None,
                    )
                else:
                    step = PlanStep(id=f"step-{step_idx}", action="edit", task=body)
            else:
                step = PlanStep(id=f"step-{step_idx}", action="edit", task=body)
            steps.append(step)
            current_step = step

    return ExecutionPlan(
        goal=goal or "Execute Markdown plan",
        project=project,
        steps=steps,
        verify_cmd=verify_cmd,
        max_repairs=max_repairs,
        rollback_on_fail=rollback_on_fail,
        continue_on_error=continue_on_error,
    )


def load_plan(
    plan_source: str | Path,
    *,
    raw_text: str | None = None,
    default_project: Path | None = None,
) -> ExecutionPlan:
    """Load an ExecutionPlan from a JSON or Markdown file path (or raw string)."""
    source_str = str(plan_source)
    if raw_text is None:
        p = Path(source_str)
        if not p.is_file():
            raise FileNotFoundError(f"Plan file not found: {plan_source}")
        text = p.read_text(encoding="utf-8")
        is_json = p.suffix.lower() == ".json" or text.lstrip().startswith("{")
    else:
        text = raw_text
        is_json = source_str.lower().endswith(".json") or text.lstrip().startswith("{")

    if is_json:
        return _parse_json_plan(text, default_project=default_project)
    return _parse_markdown_plan(text, default_project=default_project)


def _check_path_inside_project(project_root: Path, rel_path: str, label: str) -> str | None:
    root = project_root.resolve()
    p = Path(rel_path)
    if p.is_absolute():
        resolved = p.resolve()
    else:
        resolved = (root / p).resolve()
    if not resolved.is_relative_to(root):
        return f"{label} escapes project root: {rel_path}"
    return None


def validate_plan(plan: ExecutionPlan) -> list[str]:
    """Validate plan structure, required fields, and project path confinement."""
    errors: list[str] = []
    if not plan.project.is_dir():
        errors.append(f"Project directory does not exist: {plan.project}")
    if not plan.steps:
        errors.append("Plan contains zero steps.")
        return errors

    seen_ids: set[str] = set()
    for idx, step in enumerate(plan.steps, start=1):
        prefix = f"Step {idx} ({step.id})"
        if step.id in seen_ids:
            errors.append(f"{prefix}: duplicate step id '{step.id}'.")
        seen_ids.add(step.id)

        if step.action not in VALID_ACTIONS:
            errors.append(f"{prefix}: unsupported action '{step.action}'. Expected one of {', '.join(VALID_ACTIONS)}.")
            continue

        if step.mode not in VALID_MODES:
            errors.append(f"{prefix}: invalid mode '{step.mode}'. Expected one of {', '.join(VALID_MODES)}.")

        if step.action in ("replace", "create", "delete") and not step.file:
            errors.append(f"{prefix}: action '{step.action}' requires 'file'.")

        if step.action == "edit" and not step.task:
            errors.append(f"{prefix}: action 'edit' requires 'task'.")
        elif step.action == "replace" and not step.find:
            errors.append(f"{prefix}: action 'replace' requires non-empty 'find'.")
        elif step.action == "replace" and step.replace is None:
            errors.append(f"{prefix}: action 'replace' requires 'replace' string.")
        elif step.action == "create" and not (step.task or step.content is not None):
            errors.append(f"{prefix}: action 'create' requires 'task' or 'content'.")
        elif step.action == "command" and not step.command:
            errors.append(f"{prefix}: action 'command' requires 'command'.")

        if step.file:
            err = _check_path_inside_project(plan.project, step.file, f"{prefix} file")
            if err:
                errors.append(err)
        if step.cwd:
            err = _check_path_inside_project(plan.project, step.cwd, f"{prefix} cwd")
            if err:
                errors.append(err)
        for ctx_ref in step.context:
            ctx_path = _context_file_part(ctx_ref)
            if ctx_path:
                err = _check_path_inside_project(plan.project, ctx_path, f"{prefix} context")
                if err:
                    errors.append(err)
    return errors


def plan_schema_guide() -> str:
    """Return a concise JSON + Markdown plan specification for frontier planners or users."""
    return """Andare Plan Format (JSON or Markdown)

1. JSON format (recommended for programmatic handoff):
{
  "goal": "Short summary of objective",
  "project": "/abs/path/to/repo",
  "verifyCmd": "optional final test/build command",
  "maxRepairs": 2,
  "rollbackOnFail": false,
  "continueOnError": false,
  "steps": [
    {
      "id": "step-1",
      "action": "create",
      "file": "src/helper.py",
      "task": "Implement validate_slug(text: str) -> bool",
      "context": ["src/models.py:SlugConfig"]
    },
    {
      "id": "step-2",
      "action": "edit",
      "file": "src/app.py",
      "symbol": "handle_request",
      "task": "Call validate_slug before saving",
      "context": ["src/helper.py"]
    },
    {
      "id": "step-3",
      "action": "replace",
      "file": "src/config.py",
      "find": "VERSION = '1.0'",
      "replace": "VERSION = '1.1'"
    },
    {
      "id": "step-4",
      "action": "command",
      "command": "python3 -m unittest discover -s tests"
    }
  ]
}

Step actions:
- edit:     {file?, symbol?, startLine?, endLine?, search?, mode?: "patch"|"rewrite", task, context?, verifyCmd?, deferVerify?}
- replace:  {file, find, replace, replaceAll?, verifyCmd?, deferVerify?}  (deterministic, 0 LLM calls)
- create:   {file, task?, content?, overwrite?, context?, verifyCmd?, deferVerify?}
- delete:   {file, missingOk?}
- command:  {command, cwd?, expectExit?, timeoutSec?}

2. Markdown checklist format:
# Goal: Add slug validation
- Project: /abs/path/to/repo
- Verify: python3 -m unittest discover -s tests

1. [create src/helper.py] Implement validate_slug(text: str) -> bool
2. [edit src/app.py#handle_request] Call validate_slug before saving
   - context: src/helper.py
3. [command] python3 -m unittest discover -s tests
"""


def _local_plan_schema(max_steps: int) -> dict[str, Any]:
    return {
        "type": "object",
        "properties": {
            "steps": {
                "type": "array",
                "maxItems": max(1, int(max_steps)),
                "items": {
                    "type": "object",
                    "properties": {
                        "action": {"type": "string", "enum": ["edit", "create", "delete", "command"]},
                        "file": {"type": "string"},
                        "symbol": {"type": "string"},
                        "task": {"type": "string"},
                        "command": {"type": "string"},
                    },
                    "required": ["action"],
                },
            }
        },
        "required": ["steps"],
    }


def generate_local_plan(
    goal: str,
    project_root: Path,
    client: OllamaClient,
    planner_model: str = DEFAULT_LOCATOR_MODEL,
    *,
    verify_cmd: str | None = None,
    max_steps: int = 6,
    log: Callable[[str], None] = print,
) -> ExecutionPlan:
    """Generate a validated ExecutionPlan from a deterministic repo outline via local Ollama."""
    root = project_root.resolve()
    outline_info = build_repo_outline(root, include_tests=True, max_symbols_per_file=20)
    outline_text = str(outline_info.get("outline") or "")
    if len(outline_text) > 12000:
        outline_text = outline_text[:12000] + "\n... (outline truncated)"

    schema = _local_plan_schema(max_steps)
    res = client.chat(
        planner_model,
        [
            {
                "role": "system",
                "content": (
                    f"Break the coding goal into at most {max_steps} concrete ordered steps using the repository outline.\n"
                    "- Use action='edit' with existing relative 'file', optional 'symbol', and concise 'task'.\n"
                    "- Use action='create' with new relative 'file' and detailed 'task'.\n"
                    "- Use action='delete' with 'file' to remove obsolete files.\n"
                    "- Use action='command' with 'command' only for final test/build verification if needed.\n"
                    "Output JSON only matching the schema."
                ),
            },
            {
                "role": "user",
                "content": f"Goal: {goal}\n\nRepository outline:\n{outline_text}",
            },
        ],
        format_schema=schema,
        max_tokens=1024,
        temperature=0.1,
    )
    if res.prompt_tokens or res.output_tokens:
        log(f"[plan: prompt {res.prompt_tokens} tok -> {res.output_tokens} tok @ {res.tok_per_sec:.1f} tok/s]")

    obj = parse_json_relaxed(res.content) or {}
    raw_steps = obj.get("steps")
    if not isinstance(raw_steps, list) or not raw_steps:
        raise RuntimeError("Local planner produced no steps.")

    steps: list[PlanStep] = []
    for idx, item in enumerate(raw_steps[:max_steps], start=1):
        if not isinstance(item, dict):
            continue
        action = str(item.get("action") or "edit").strip().lower()
        if action not in ("edit", "create", "delete", "command"):
            action = "edit"
        fpath = str(item.get("file") or "").strip() or None
        sym = str(item.get("symbol") or "").strip() or None
        task_txt = str(item.get("task") or "").strip() or None
        cmd_txt = str(item.get("command") or "").strip() or None

        if action == "command" and not cmd_txt:
            continue
        if action in ("create", "delete") and not fpath:
            continue
        if action == "edit" and not task_txt:
            task_txt = goal
        if action == "create" and not task_txt:
            task_txt = goal
        if fpath and _check_path_inside_project(root, fpath, "plan") is not None:
            continue

        steps.append(
            PlanStep(
                id=f"step-{idx}",
                action=action,
                file=fpath,
                symbol=sym,
                task=task_txt,
                command=cmd_txt,
            )
        )

    if not steps:
        raise RuntimeError("Local planner produced no valid steps after validation.")

    plan = ExecutionPlan(
        goal=goal,
        project=root,
        steps=steps,
        verify_cmd=verify_cmd,
    )
    errs = validate_plan(plan)
    if errs:
        raise RuntimeError("Generated plan failed validation: " + "; ".join(errs))
    return plan
