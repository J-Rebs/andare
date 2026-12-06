# Andare Changelog & Tuning Log

A concise running log of architectural changes, model presets, and local-inference findings as Andare evolves.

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
