# Andare Changelog & Tuning Log

A concise running log of architectural changes, model presets, and local-inference findings as Andare evolves.

## 2026-12-14 — Deterministic Exploration, Pre-Filtered Command Runner & Swift Support `[blog-topic]`
- **Blog topic**: *"Why Zero-LLM Determinism (`andare_outline`, `andare_read_symbol`) + Pre-Filtered `andare_run` Beat Post-Hoc Local Summarization"* — auditing why an earlier greenfield Swift build saved `0` remote tokens, then flipping the ROI to **90.6% cumulative token reduction (`~36,044 -> ~3,394` tok)** across 5 live MCP turns on `ecco`.
- **Deterministic skeleton & symbol slicing (`src/andare/outline.py`)**: Added zero-LLM `andare_outline` and `andare_read_symbol` supporting Swift, Java, Python, TS/JS, Go, and Rust with brace/indent boundary scanning and path-traversal guards.
- **Pre-filtered command runner (`src/andare/runner.py`)**: Added `andare_run`, keeping verbose >40-line stdout/stderr out of remote context (saving raw logs to `~/.andare/logs/`, extracting compiler errors & test summaries deterministically, with optional local LLM summary).
- **Swift support & tests (`src/andare/{index,verify,mcp_server}.py`, `tests/test_pipeline.py`)**: Added `.swift` indexing/declaration cues, `scripts/build.sh` / `Package.swift` / `swiftc` verification detection, and warning filtering; `13/13` unit tests passing (`0.203s`).

## 2026-12-14 — Stdlib Python MCP Server (`andare mcp`) & Remote-to-Local Token Delegation `[blog-topic]`
- **Blog topic**: *"Delegating From Cloud Models to a Local 3B Agent via MCP: Cutting Remote Context Tokens by 90%+"* — wiring Andare v2 (`andare_index`, `andare_locate`, `andare_summarize`, `andare_edit`) into Antigravity via stdio MCP (`~/.gemini/config/mcp_config.json`) so remote agents offload large-file localization, log compression, and mechanical single-file edits to `Ministral-3-3B` / `LFM2.5-1.2B` on an 8 GB Mac.
- **MCP server & solo default (`src/andare/{mcp_server,summarize,ollama,__main__}.py`)**: Added zero-dependency JSON-RPC 2.0 MCP stdio server (`./andare mcp`), CLI `locate`/`summarize` subcommands, `Ministral-3-3B` solo default (`DEFAULT_CODER_MODEL = DEFAULT_LOCATOR_MODEL`), and `"keep_alive": "15m"` to keep Metal GPU warm across calls.
- **Benchmarks (`docs/experiments.md`)**: Logged 7-model matrix (`Ministral-3-3B` solo won at `28.5s` 1st-shot pass) plus live MCP delegation savings on `ecco`: **95.5%** reduction on `andare_locate` (`~981` vs `~21,738` tok, `11.4s` / `7.4s` warm), **94.0%** on `andare_summarize` (`~69` vs `~1,147` tok, `4.8s`), and **98.4%** on `andare_edit` (`~355` tok verified diff, `23.5s`); `9/9` unit tests passing.

## 2026-12-14 — Andare v2 Clean-Slate Reset in Stdlib Python `[blog-topic]`
- **Blog topic**: *"Using AI to Build AI: Asking AI to Patch a Complex Design vs. Exploring Alternatives and Resetting to Simplicity"* — lessons from resetting Andare from ~90 Java/Maven files (`13,422` lines of AST/BM25/JSON-escape rescue layers) to a 7-file stdlib Python 3 CLI (`1,732` lines total incl. tests & launcher) after observing how 1B–3B local models actually fail and succeed on an 8 GB Mac.
- **4-stage disk-backed pipeline (`src/andare/{ollama,index,locate,edit,verify,__main__}.py`)**: lazy `mtime`-cached compaction (`LFM2.5-1.2B`), deterministic `temperature=0.0` GBNF enum zoom (`Ministral-3-3B`: `dir → file → chunk → <=75-line window` with promoted `[switch; commands: /...]` tags and bare method names), 2-step raw-code edit (`Qwen2.5-Coder-3B`: GBNF JSON anchor `INSERT_AFTER`/`INSERT_BEFORE`/`REPLACE_LINES` + plain markdown-fenced code block with zero JSON string escaping), and atomic real-build verification (`mvn -B --no-transfer-progress test-compile` / `py_compile`, restoring contents and `(atime_ns, mtime_ns)` on rollback, capping repair diagnostics to top 5 filtered compiler errors).
- **Verification**: `6/6` Python `unittest` tests passing (`0.09s`); `29s` warm end-to-end run on an isolated `ecco` copy (`0` scout calls across 53 files, compiled on first shot, packaged, and executed `/delight` cleanly).

## 2026-12-09 — AST-Backed Whole-Repo `/explain` & `/overview` Prompting Guide
- **Whole-repo onboarding (`CodeExplainer` + `AndareCli`)**: Running `/explain` (with no target), `/explain repo`, `--explain repo`, `/overview`, or asking a general repo question in `/helper` now feeds a BM25-targeted JDK 21 AST Repo Map (`buildBm25RepoSlice`) into `ministral` with a dedicated Repo-Guide prompt that summarizes hub classes, extension points, and 3 plain-English `/code` example prompts naming exact `Class#method` targets.

## 2026-12-08 — AST/javac Splice Guardrails, `~/.andare/traces/` Diagnostics, `liquid-fast`/`liquid-big`, & `qwen` Presets `[blog-topic]`
- **Blog topic**: *"Why a Deterministic JDK 21 `JavacTask` AST Splicer + In-Memory Type-Check Gate Beats 1.7B–3B `SEARCH/REPLACE` on an 8 GB Mac"* — field comparison of `LFM3-1.7B`, `LFM2-2.6B`, `Qwen2.5-Coder-3B`, and `Ministral-3-3B-Instruct` inside the exact same grammar-constrained 4-stage AST pipeline (including catching a static-vs-instance bug in `< 50 ms` before `[y/N]`).
- **Fixed duplicate-member / runaway repair bugs (`JavaAstSplicer` + `LiquidCodingPipeline`)**:
  - Removed silent fallback from missing `REPLACE_SYMBOL` targets to `insertBeforeClassClose` (which previously appended duplicate constructors/methods when a model passed a class name).
  - Added deterministic AST duplicate-type & duplicate-signature checks plus an in-memory JDK 21 `javac` type-check gate against `target/classes` before `[y/N]` approval, aborting invalid splices instead of writing broken code.
  - Restricted Stage 4 compiler repairs strictly to files modified in Stage 3 so downstream test failures never mutate unrelated test files.
- **Per-run diagnostic traces (`~/.andare/traces/<project>-<timestamp>.md`)**: Logs Stage 1 BM25 slice, Stage 2 routing JSON, Stage 3 splice JSON + AST/javac gate diagnostics, and Stage 4 verification output outside the target repo.
- **Fixed empty BM25 slice on large hub classes (`JavaAstRepoMapper.formatCompactSlice`)**: Capped per-file AST blocks (`600` chars on a clean line boundary, `2600` total slice budget) so a 60-method class like `ChatCli.java` never trips the total budget on file #1 and empties the slice.
- **New presets & unified 4-stage pipeline (`ModelPreset` + `QwenCoderProfile` + `DualModelOrchestrator`)**: Added `liquid-fast` (alias for `LFM3-1.7B`), `liquid-big` (`LFM2-2.6B`), `liquid-8b` (`LFM2.5-8B-A1B`), `qwen` (`qwen2.5-coder:3b`), and `qwen-7b` (`qwen2.5-coder:7b`), enabled the 4-stage AST-splicing pipeline for Liquid, Qwen, and Ministral, and promoted `ministral` (`Ministral-3-3B-Instruct`) back to the 8 GB default after field verification showed it completing multi-file Java 21 tasks + `javac` gate auto-healing cleanly (`65/65` tests in `ecco`).

## 2026-12-07 — 4-Stage `LFM3-1.7B` Deterministic AST-Splicing Pipeline (8 GB M2 Default)
- **Switched 8 GB singular default (`liquid`) to `LFM3-1.7B` (`ModelPreset` + `LiquidLocalProfile`)**: Configured `hf.co/LiquidAI/LFM3-1.7B-GGUF:Q4_K_M` (`~1.02 GiB`) as both Planner & Coder on `<= 10 GiB` Macs (`num_gpu=99` full Metal offload, `num_ctx=4096`, `temperature=0.1`, `num_predict=512`, 0s swap), retaining `liquid-1.2b` and `liquid-2.6b`.
- **Grammar-constrained Ollama JSON turns with `think: false` (`OllamaModelClient.chatStructured`)**: Passes strict JSON Schema `format` + `"think": false` to `/api/chat` so `LFM3-1.7B` emits 100% valid JSON without spending token budget on forced thinking preambles or failing custom `<<<SEARCH` delimiters.
- **Stage 1 Okapi BM25 + 1-hop collaborator slicing (`JavaAstRepoMapper`)**: Upgraded AST extraction with exact `SourcePositions` character/line spans, class field declarations, and BM25 top-9 class slicing (`~300–450` tokens).
- **Stages 2–4 deterministic AST splicer & enclosing-symbol repair (`JavaAstSplicer` + `LiquidCodingPipeline`)**: Routes ordered file edits (`num_predict=180`), splices `REPLACE_SYMBOL`, `INSERT_MEMBER`, `REPLACE_LINES`, and `NEW_FILE` by exact `JavacTask` offsets (propagating newly created class signatures across multi-file steps), validates syntax in `< 10 ms` in memory with 1 auto-heal retry before `[y/N]` diff preview, and maps `mvn test` compiler errors back to the enclosing AST method for targeted repair.

## 2026-12-07 — Deterministic Ultra-Dense JDK 21 AST Repo Map (0 LLM Tokens) & 3-Stage Coding Loop
- **Replaced LLM-generated repo mapping with deterministic JDK 21 AST extraction (`JavaAstRepoMapper` + `RepoMapper`)**: Uses the built-in `jdk.compiler` `JavacTask` + `TreeScanner` (zero external dependencies) with incremental file-mtime caching to parse `.java` files in `< 50 ms`.
- **80–85% token compression + hub centrality ranking**: Strips `package`/`import`, comments, method bodies, trivial getters/setters, and `toString`/`hashCode`/`equals`; preserves relative paths, `extends`/`implements`, behavioral annotations, constructor/method signatures, outbound `calls:` edges, and sorts architectural hub classes first via `used_by` + 4-iteration PageRank.
- **Offline `--map` & instant `/map` (`CliConfig` + `AndareCli` + `DualModelOrchestrator`)**: Stage 1 builds/refreshes the AST map in 0 LLM tokens and injects it directly into Stage 2 (`PLAN`) and Stage 3 (`CODE`).

## 2026-12-06 — Cached AI Repo Map (`Liquid` Mapper) + 8K-Context `Ministral 3B` Coder Pair
- **Cached AI Repo Representation (`RepoMapper` + `/map [refresh]`)**: Liquid (`LFM2.5-1.2B`) distills a factual ~350-word architectural cheat-sheet (Entrypoints & State Owners, Key Interfaces & Contracts, Package Layout, Build & Test Conventions) once per project into `~/.andare/maps/<project>-<hash>.md` (zero untracked files in target repos) and injects it into both `[PLAN]` and `[CODE]`.
- **8 GB Default Pair (`Liquid` Mapper/Planner + `Ministral 3B` 8K Coder)**: Widened `MinistralPlannerProfile` on 8 GB Macs to `num_ctx=8192` (`20` Metal GPU layers, `num_predict=1800`) and paired `LIQUID` as Planner/Mapper with `MINISTRAL_PLANNER` as Coder (`ModelPreset.recommendedCoderFor`).

## 2026-12-06 — Max-Grug 8 GB Pivot: Liquid AI (`LFM2.5-1.2B`) Default, `ask_user` & `list_files` Tools, & Class-Header Grounding
- **Singular 8 GB default -> `liquid` (`ModelPreset` + `LiquidLocalProfile`)**: Added `hf.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF:Q4_K_M` (`~0.68 GiB`, full Metal GPU `num_gpu=99`, `num_ctx=8192`, `num_batch=512`) as the singular default for both Planner and Coder on `<= 10 GiB` Macs (0s swap, lowest RAM footprint), plus `liquid-2.6b` (`~1.46 GiB`) and one-command `/use ministral` upgrade for richer `/helper` explanations.
- **Ask-before-guessing & directory awareness (`AskUserTool` + `ListFilesTool`)**: Added `ask_user` so Andare can ask clarifying questions when a task or target class is ambiguous, and `list_files` so it can inspect exact package directories when deciding where files live or belong.
- **Native `edit_file` & inspection tools for Coder (`DualModelOrchestrator` + `EditFileTool`)**: Exposed `edit_file` (with `mode="overwrite"` support alongside `replace` and `new`) plus `list_files`, `read_file`, `read_symbol`, `search_code`, and `ask_user` directly to the Coder phase, so compact models like `LFM2.5-1.2B-Instruct` can read missing interfaces/files and apply `[y/N]`-approved diffs via native JSON tool calls (with `<<<EDIT` text blocks retained as fallback).

## 2026-12-06 — Fix Empty Reasoning Replies, Stream `message.thinking`, & Default 8 GB to 0s-Swap `Ministral-3B-Instruct`
- **Root cause of empty `Coder response:` (`ollama.log`)**: Ollama `0.40.21` puts `Ministral-3-3B-Reasoning` inner monologues into `message.thinking` rather than `message.content`; the model burned all `2200` tokens in `message.thinking` (`167.8 tok/s` prefill, `19.0 tok/s` decode) leaving `message.content` empty (`""`).
- **Stream `message.thinking` (`OllamaModelClient`)**: Emits `message.thinking` wrapped in `[THINK]...[/THINK]` to `tokenConsumer` so reasoning models show live progress instead of a blank screen, while keeping `content` clean for `DiffParser`.
- **0s-swap 8 GB default (`ModelPreset` + `MistralPlannerProfile`)**: Defaulted `<= 10 GiB` Coder to `MINISTRAL_PLANNER` (`Ministral-3-3B-Instruct`, `num_ctx=6144`, `num_predict=1600`, `20` Metal GPU layers) so `[PLAN]` -> `[CODE]` has zero model swap and zero hidden `thinking` token burn; `ministral-reasoning` remains available via `--coder-preset ministral-reasoning`.
- **Planner fallback & `ReadFileTool` alias (`DualModelOrchestrator` + `ReadFileTool`)**: Synthesizes a clean `CodingPlan` from inspected files if Planner emits raw `[TOOL_CALLS]` text on wrap-up, and accepts `"file"` as an alias for `"path"` in `read_file`.

## 2026-12-06 — 20x Faster 8 GB Coding: Metal-Resident `Ministral-3B-Reasoning`, `[THINK]` Parser, & Bounded Planner
- **Diagnosed 8 GB SSD swap-thrash bottleneck (`vm_stat` + `ollama.log`)**: With macOS + IDE consuming ~4.3 GiB of unified memory, `Mamba-Codestral-7B` (`4.37 GB` weights + `2 x 263.5 MiB` Mamba2 checkpoints = `~4.9 GB`) exceeded free physical RAM (~2.8 GiB), forcing `llama-server` down to `456 MB` RSS (`U+` disk page-in sleep: `9 tok/s` prefill = `295s`, `<1 tok/s` decode).
- **Switched 8 GB default Coder to `ministral-reasoning` (`ModelPreset` + `MistralPlannerProfile`)**: Added `hf.co/mistralai/Ministral-3-3B-Reasoning-2512-GGUF:Q4_K_M` (`~2.00 GiB`) with `num_gpu=20` Metal offload, `num_ctx=6144`, `num_batch=256`, `num_predict=2200`, `temperature=0.15` — fitting 100% in physical RAM + Metal GPU (`~25–35 tok/s`, zero SSD swap) while keeping `codestral-local` (`num_gpu=0` + memory advisory) selectable via `--coder-preset codestral-local`.
- **Reasoning-safe `DiffParser` (`stripThinkingBlocks`)**: Strips `[THINK]...[/THINK]` and `<think>...</think>` scratchpads before parsing `<<<EDIT` / `<<<NEW_FILE` blocks so draft edits inside inner monologues are never applied.
- **Dot-qualified class resolution & clean comment rules (`WorkspaceGuard` + `DualModelOrchestrator`)**: Resolves dot-separated Java class targets (e.g. `<<<EDIT com.ecco.ChatCli`) automatically to `src/main/java/com/ecco/ChatCli.java`, lists exact loaded file paths in the Coder prompt, caps Planner inspection at `5` unique tool calls (`project_structure` omitted since already embedded), and forbids self-note/TODO meta-comments.

## 2026-12-06 — Field-Test Fixes: Grounded Planner-to-Coder Handoff, Live Streaming, & Path Safety
- **Carried Planner findings into Coder (`DualModelOrchestrator` + `CodingPlan`)**: Retained read-only tool excerpts (`read_symbol`, `read_file`, `search_code`, `analyze_log`) across the Planner-to-Coder swap, extracted qualified class/member symbols (`pkg.Class`, `Class#method`) from Planner outputs, and printed `Grounded context: ~N chars passed to coder.` before generation.
- **Live token streaming & cold-load feedback (`DualModelOrchestrator` + `CodeExplainer` + `AndareCli`)**: Wired `InferenceObserver` cold-load notifications (`loading model into RAM...` -> `model loaded, processing prompt...`), live token streaming during `[CODE]` and `[HELPER]`, and `[coder: prompt N tok -> wrote M tok @ X.X tok/s]` receipts.
- **Shadow-file protection & fuzzy edit resolution (`EditFileTool` + `WorkspaceGuard`)**: `<<<EDIT` resolves package-relative paths (`com/.../File.java`) to `src/main/java/...`, and `<<<NEW_FILE` refuses to create duplicate `.java` files outside `src/` when a matching class already exists under `src/`.
- **Method outline on large classes (`ReadSymbolTool`)**: Appends `Methods in <Class>: ...` with line ranges when a class dump truncates at `MAX_CHARS`, helping the Planner target exact methods in large files like `ChatCli`.
- **Clean target repos (`Main`)**: Moved `ollama.log` from `<project>/.andare/ollama.log` to `~/.andare/ollama.log`.
- **Verification**: `mvn test` passing (`22/22` tests across 12 suites).

## 2026-12-06 — Initial Release: Local Dual-Model Java Coding Companion & Helper Mode

### 100% Local, Zero-API-Key Dual-Model Pipeline (`Ministral` + `Codestral` / `JetBrains Mellum`)
- **Zero API keys enforced (`CliConfig` + `ModelClientFactory`)**: Rejects `--api-key` flags and connects strictly to local Ollama (with automatic `ollama serve` lifecycle management via `OllamaLocalRuntime`) or local OpenAI-compatible servers (`llama-server`, LM Studio).
- **Hardware-aware model presets (`ModelPreset` + `ModelProfileRegistry`)**:
  - **Planner (`ministral`, default)**: `hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M` (~2.15 GiB, `num_ctx=4096`, `num_gpu=20` on 8 GB Apple Silicon).
  - **Coder presets**: `codestral-local` (`hf.co/viniciusianni/Mamba-Codestral-7B-v0.1-Q4_K_M-GGUF`, ~3.86 GiB, default on `<= 10 GiB` RAM via CPU `mmap` `num_gpu=0`), `mellum` (`hf.co/JetBrains/Mellum2.1-12B-A2.5B-Instruct-GGUF:MXFP4_MOE`, ~6.55 GiB, default on `11–22 GiB`), `mellum-thinking` (~6.55 GiB), and `codestral-22b` (`codestral:22b`, ~13.30 GiB on `24 GiB+`).
- **RAM-safe sequential swap (`DualModelOrchestrator`)**: Unloads the Planner (`keep_alive: 0`) before loading the Coder on constrained memory (`<= 12.5 GiB`) or whenever Planner != Coder, and unloads the Coder in `finally`.

### Extensible `LanguagePack` SPI & First-Class Java Support
- **Extensible SPI (`LanguagePack` + `LanguageRegistry`)**: Isolates project discovery, symbol parsing, log parsing, and build/test commands behind `LanguagePack` with both direct registration and `ServiceLoader` discovery (`docs/extending-languages.md`).
- **First-class Java pack (`com.andare.lang.java`)**:
  - `JavaProjectAnalyzer`: Parses Maven (`pom.xml`, multi-module) and Gradle (`build.gradle*`, `settings.gradle*`) dependencies, Java release version, source/test roots, entrypoints, and `Foo.java <-> FooTest.java` pairings.
  - `JavaSourceParser`: Strips `//`, `/*...*/`, `"""..."""` text blocks, `"..."`, and `'...'` into spaces while preserving `\n` for exact 1-based line ranges and brace matching across types, constructors, and methods.
  - `JavaLogAnalyzer`: Parses and deduplicates multi-line stack traces (following `Caused by:`), Maven/`javac` compiler diagnostics, Surefire test failures, and `ERROR`/`WARN` lines, resolving stack frames back to workspace files with ±3 line source snippets.

### Safe `[y/N]`-Approved Edits, Undo Stack, & Build/Test Verification
- **Structured diff pipeline (`DiffParser` + `UnifiedDiffRenderer` + `EditFileTool`)**: Parses `<<<EDIT` / `<<<NEW_FILE` blocks, renders colorized unified diffs, guards paths with `WorkspaceGuard`, records `UndoHistory` snapshots (`/undo`), and requires `[y/N]` approval before every write.
- **Verification & self-repair (`RunBuildTestTool`)**: Runs `[y/N]`-approved `mvn test` / `gradle test` commands (90s timeout, closed `stdin`), parses compiler/test failures via `JavaLogAnalyzer`, and feeds diagnostics back to the Coder for up to 2 repair attempts.

### Read-Only Helper / Mentor Mode (`/helper`, `/explain`, `--explain`)
- **`CodeExplainer`**: Excludes all write/exec tools (`tools.definitions(false)`), assembles a grounded study packet (line-numbered source, imports, workspace callers, matching unit test, and project overview), and explains Role & Collaborators, Walkthrough, Java Concepts, Watch-outs, and "Try It Yourself" steps.

### Verification
- `mvn test`: **19/19** offline JUnit 5 tests passing across 12 test suites.
- Smoke-tested `./andare --help` and `./andare --project ../ecco --structure` (detected Maven, Java 21, `12` packages, `102` types, `12` test pairings).
