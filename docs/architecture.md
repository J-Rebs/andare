# Andare Architecture

Andare is organized into six small, testable Java 21 packages under `com.andare`:

```text
stdin / CLI -> AndareCli -> DualModelOrchestrator (CODE / PLAN) or CodeExplainer (HELPER)
                   |                  |                                  |
                   v                  v                                  v
            LanguageRegistry     ModelClient (Ollama / local OAI)   ToolRegistry
                   |                  ^                             (read-only vs write/exec)
                   v                  |
           JavaLanguagePack    ModelProfileRegistry + HardwareProfile
```

## 1. Coding Pipelines (`LiquidCodingPipeline` & `DualModelOrchestrator`)

### A. 4-Stage `LFM3-1.7B` Deterministic Pipeline (`com.andare.agent.LiquidCodingPipeline` — 8 GB Default)
When running a Liquid model (`liquid` = `hf.co/LiquidAI/LFM3-1.7B-GGUF:Q4_K_M`, `num_gpu=99`, `num_ctx=4096`, `temperature=0.1`, `think=false`) on a Java workspace:
1. **Stage 1 — Deterministic AST Repo Map + Okapi BM25 Slicing (`0` LLM tokens, `< 50 ms`):**
   - `JavaAstRepoMapper` parses `.java` files via JDK 21 `JavacTask` + `TreeScanner` + `SourcePositions` (cached by mtime) and selects the top 9 most relevant classes (`~300–450` tokens) using Okapi BM25 + hub centrality + 1-hop collaborator closure.
2. **Stage 2 — Grammar-Constrained Routing (`ROUTE`, `num_predict=180`):**
   - `OllamaModelClient.chatStructured(...)` enforces a JSON Schema (`format`) with `"think": false` to emit `orderedFiles: [{ filePath, anchorSymbol, changeSummary }]` (or `clarifyingQuestion` routed through `AskUserTool`).
3. **Stage 3 — AST `SourcePositions` Splicing & In-Memory Syntax Gate (`SPLICE`):**
   - Per file, `JavaAstSplicer` splices `REPLACE_SYMBOL` (with overload arity matching), `INSERT_MEMBER`, `REPLACE_LINES`, or `NEW_FILE` by exact AST character offsets — zero verbatim `SEARCH` reproduction — hoists/deduplicates imports, checks syntax in `< 10 ms` via `JavacTask` (with 1 automatic JSON syntax-heal retry), previews a `[y/N]` unified diff (`EditFileTool` + `UndoHistory`), and forwards newly created signatures to subsequent file steps.
4. **Stage 4 — Build/Test Verification & Targeted AST Symbol Repair:**
   - Runs `RunBuildTestTool` (`mvn test` / `gradle test`), parses compiler/test errors via `JavaLogAnalyzer`, maps failing line numbers back to their enclosing AST method, and runs targeted repairs.

### B. Multi-Turn Planner/Coder Pipeline (`com.andare.agent.DualModelOrchestrator` — `Ministral` / `Mellum` / `Codestral`)
1. **Plan Phase (`Planner`)**:
   - Receives the deterministic AST Repo Map and any pinned logs/files, runs up to 3 bounded read-only tool rounds, and emits a `CodingPlan`.
2. **RAM-Safe Sequential Swap**:
   - Unloads the Planner (`keep_alive: 0`) whenever Planner != Coder so two models never contend for unified memory.
3. **Code & Verify Phase (`Coder`)**:
   - Applies changes via `edit_file` or `<<<EDIT` blocks (`DiffParser`), previews `[y/N]` unified diffs with `/undo` snapshots, and verifies via `RunBuildTestTool`.

## 2. Language Pack SPI (`com.andare.lang`)

All language-specific behavior sits behind `LanguagePack`:
- `detectProject(Path)`
- `analyzeProject(Path)` -> `ProjectStructure`
- `parseFile(Path, String)` -> `List<SourceSymbol>`
- `parseLog(String, Path)` -> `List<LogIssue>`
- `defaultBuildCommand(Path)` & `defaultTestCommand(Path, String)`

`JavaLanguagePack` (`com.andare.lang.java`) implements:
- **`JavaSourceParser`**: strips `//`, `/*...*/`, `"""..."""`, `"..."`, and `'...'` into spaces while preserving `\n`, giving accurate 1-based line ranges and brace matching for types, constructors, and methods.
- **`JavaProjectAnalyzer`**: reads `pom.xml` (Maven) or `build.gradle*`/`settings.gradle*` (Gradle), maps source/test roots, dependencies, entrypoints, and `Foo.java <-> FooTest.java` pairings.
- **`JavaLogAnalyzer`**: groups stack traces (following `Caused by:`), Maven/`javac` compiler errors, JUnit/Surefire test failures, and `ERROR`/`WARN` log lines, resolving stack frames back to workspace files with ±3 line snippets.

## 3. Helper / Mentor Mode (`com.andare.helper.CodeExplainer`)

When running `/helper`, `/explain <target>`, or `--explain <target>`:
- Write and command tools are excluded (`tools.definitions(false)`).
- `CodeExplainer` assembles a grounded study packet containing line-numbered source, imports, workspace callers (`SearchCodeTool`), matching unit test path, and project overview.
- The model explains Role & Collaborators, Walkthrough, Java Concepts & Design Choices, Edge Cases, and "Try It Yourself" steps so the user can code independently.
