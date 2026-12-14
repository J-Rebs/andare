# Andare v2

A minimal, stdlib-only Python 3 local coding agent and autonomous plan executor designed for small models running on Ollama (8 GB Apple Silicon).

## Architecture

Andare v2 pairs zero-LLM deterministic context tools (`outline`, `read`, `search`, `run`) with local Ollama execution backed by inspectable run & index state in `~/.andare/v2/<project>/`:

1. **`index`** (`LFM2.5-1.2B`) — Lazily summarizes stale source files (by `mtime`) into `chunks/*.toc.txt` and `repo-index.txt`, enriched with deterministic cues (`[switch; commands: /...]`, method headers).
2. **`locate`** (`Ministral-3-3B`) — Narrows `directory → file → chunk → 75-line window` via tiny GBNF `"enum"` JSON calls when a target path isn't provided explicitly.
3. **`edit`** (`Ministral-3-3B` default, single-model zero-swap) — Supports deterministic targeting (`--file`, `--symbol`, `--lines`, `--search`), extra context packing (`--context`), `replace_window` for small symbols, or anchor+fenced-code patching (`INSERT_AFTER`, `INSERT_BEFORE`, `REPLACE_LINES`) with up to 2 verify-repair passes.
4. **`exec` & `plan`** — Executes multi-step JSON or Markdown plans (`create`, `edit`, `replace`, `delete`, `command`) locally with atomic pre-run backups, deferred project-wide verification, cross-file verify repair, `--dry-run`, `--rollback-on-fail`, `--resume`, `--background`, and compact completion reports (`report.json`, `patch.diff`).
5. **`verify`** — Runs real build/syntax checks (`pom.xml`, `gradlew`, `Package.swift`/`scripts/build.sh`/`swiftc`, `Cargo.toml`, `go.mod`, `tsconfig.json`, `.py`, `.sh`, `.json`) atomically, filtering noise so only top error lines reach repair turns.

## Usage

```bash
# Execute a multi-step JSON or Markdown plan locally and get a compact report
./andare exec plan.json --json
./andare exec plan.md --dry-run
./andare exec plan.json --background --json
./andare exec --schema

# Inspect or roll back recorded runs
./andare runs --project /path/to/repo
./andare runs --project /path/to/repo --show latest --json
./andare runs --project /path/to/repo --rollback latest

# Generate a plan locally from zero-LLM repo outline (optionally execute immediately)
./andare plan "Add a /ping command" --project /path/to/repo --out plan.json

# Targeted single-file edit (deterministic symbol/lines/search targeting skips repo locate)
./andare edit "Handle /slug command" --project /path/to/repo --file src/router.py --symbol dispatch_command --context src/slugs.py:slugify

# Zero-LLM deterministic context & command tools
./andare outline --project /path/to/repo
./andare read src/router.py --symbol dispatch_command --project /path/to/repo
./andare search "dispatch_command" --project /path/to/repo
./andare run "python3 -m unittest discover -s tests" --project /path/to/repo

# Legacy local-LLM index / locate / walk / summarize
./andare index --project /path/to/repo
./andare locate "Where are slash commands handled?" --project /path/to/repo --json --with-code
mvn test 2>&1 | ./andare summarize --focus "test counts and failures"
./andare walk "Where are slash commands handled?" --project /path/to/repo

# Run as a stdio MCP server (for Antigravity / agent delegation)
./andare mcp
```

To register globally in `~/.gemini/config/mcp_config.json`:

```json
{
  "mcpServers": {
    "andare": {
      "command": "/Users/joe/Documents/projects/andare/andare",
      "args": ["mcp"]
    }
  }
}
```

Run unit tests:

```bash
PYTHONPATH=src python3 -m unittest discover -s tests -v
```
