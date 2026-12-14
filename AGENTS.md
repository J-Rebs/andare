# Andare — Agent Guide

Andare has two decoupled layers:
1. **Standalone local-LLM CLI & Plan Executor** (uses Ollama): `./andare exec|plan|runs|edit|index|locate|walk|summarize` plus zero-LLM `./andare outline|read|search|run` (`src/andare/plan.py`, `executor.py`, `edit.py`, `locate.py`, `index.py`, `summarize.py`, `ollama.py`, `verify.py`). `exec` accepts JSON or Markdown plans and executes `create`, `edit`, `replace`, `delete`, and `command` steps with atomic backups, rollback, resume, and compact completion reports.
2. **Deterministic zero-LLM MCP server** (`./andare mcp --profile deterministic`, default): exposes `andare_outline`, `andare_read_symbol` (single + batch `reads`), `andare_search`, and `andare_run` with compact plain-text outputs (`src/andare/outline.py`, `search.py`, `runner.py`, `mcp_server.py`). Pass `--profile full` only when exposing local-LLM MCP tools (`andare_index`, `andare_locate`, `andare_summarize`, `andare_edit`).

## Test Command
```bash
PYTHONPATH=src python3 -m unittest discover -s tests -v
```

## Notes
- Pure Python stdlib (no third-party pip runtime dependencies); unit tests (`tests/test_pipeline.py`, `tests/test_plan_executor.py`) mock Ollama via `FakeClient` so all `26` tests run offline in `<1s`.
- Benchmark and token-audit results belong in `docs/experiments.md`.
- After editing `mcp_server.py`, `outline.py`, `search.py`, or `runner.py`, long-lived MCP processes need a restart/reload to pick up changes.
