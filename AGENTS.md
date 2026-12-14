# Andare — Agent Guide

Andare has two decoupled layers:
1. **Standalone local-LLM CLI** (uses Ollama): `./andare index|locate|walk|edit|summarize` (`src/andare/index.py`, `locate.py`, `edit.py`, `summarize.py`, `ollama.py`, `verify.py`). Runs freely on its own for local coding/benchmarks.
2. **Deterministic zero-LLM MCP server** (`./andare mcp --profile deterministic`, default): exposes `andare_outline`, `andare_read_symbol` (single + batch `reads`), `andare_search`, and `andare_run` with compact plain-text outputs (`src/andare/outline.py`, `search.py`, `runner.py`, `mcp_server.py`). Pass `--profile full` only when exposing local-LLM MCP tools (`andare_index`, `andare_locate`, `andare_summarize`, `andare_edit`).

## Test Command
```bash
PYTHONPATH=src python3 -m unittest discover -s tests -v
```

## Notes
- Pure Python stdlib (no third-party pip runtime dependencies); unit tests mock Ollama via `FakeClient` so they run offline in `<1s`.
- Benchmark and token-audit results belong in `docs/experiments.md`.
- After editing `mcp_server.py`, `outline.py`, `search.py`, or `runner.py`, long-lived MCP processes need a restart/reload to pick up changes.
