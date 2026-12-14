# Andare v2

A minimal, stdlib-only Python 3 local coding agent designed for small models running on Ollama (8 GB Apple Silicon).

## Architecture

Andare v2 replaces heavy AST/JSON machinery with 4 small stages backed by inspectable files in `~/.andare/v2/<project>/`:

1. **`index`** (`LFM2.5-1.2B`) — Lazily summarizes stale source files (by `mtime`) into `chunks/*.toc.txt` and `repo-index.txt`, enriched with deterministic cues (`[switch; commands: /...]`, method headers). Warm runs make 0 scout calls.
2. **`locate`** (`Ministral-3-3B`) — Narrows `directory → file → chunk → 75-line window` via tiny GBNF `"enum"` JSON calls over compact cue/header summaries.
3. **`edit`** (`Qwen2.5-Coder-3B`) — Split into two tiny calls so code never lives inside JSON strings:
   - **Call 3a (Anchor):** GBNF JSON picking `INSERT_AFTER`, `INSERT_BEFORE`, or `REPLACE_LINES` + line numbers.
   - **Call 3b (Code):** Plain-text fenced code block inserted non-destructively at the anchor.
4. **`verify`** — Runs the project's real build check (e.g. `mvn -q test-compile`, `python3 -m py_compile`) atomically, sends at most the top 5 error lines for 1 repair turn if needed, prints a unified diff, and prompts `Apply? [y/N]`.

## Usage

```bash
# Index (or refresh) a repository
./andare index --project /path/to/repo

# Explore a repository read-only ("go for a hike")
./andare walk "Where are slash commands handled?" --project /path/to/repo

# Apply a targeted edit with build verification and diff preview
./andare edit "Add a /delight slash command" --project /path/to/repo
```

Run unit tests:

```bash
PYTHONPATH=src python3 -m unittest discover -s tests -v
```
