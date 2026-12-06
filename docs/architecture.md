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

## 1. Dual-Model Local Pipeline (`com.andare.agent.DualModelOrchestrator`)

1. **Plan Phase (`Planner`, default `Ministral 3B`)**:
   - Receives `ProjectStructure.toCompactSummary(...)` and any pinned logs/files.
   - May invoke read-only tools (`project_structure`, `read_symbol`, `read_file`, `search_code`, `analyze_log`) for up to 4 rounds.
   - Emits a concise `CodingPlan` (`Files`, `Symbols`, `Steps`, `Verify`).
2. **RAM-Safe Sequential Swap**:
   - On machines with `<= 12.5 GiB` RAM (or whenever Planner != Coder), Andare explicitly calls `client.unloadModel(plannerModel)` (`keep_alive: 0`) before loading the Coder so two models never contend for unified memory.
3. **Code & Verify Phase (`Coder`, default `Mamba-Codestral-7B` on 8 GB / `JetBrains Mellum 2.1` on 16 GB)**:
   - Receives the `CodingPlan`, exact line-numbered source for target files/symbols, and parsed log diagnostics.
   - Outputs `<<<EDIT ...` / `<<<NEW_FILE ...` blocks parsed by `DiffParser`.
   - `EditFileTool` renders a unified diff via `UnifiedDiffRenderer`, prompts `Allow? [y/N]`, pushes a snapshot onto `UndoHistory`, and writes inside `WorkspaceGuard`.
   - `RunBuildTestTool` runs Maven/Gradle tests after `[y/N]` approval and parses failures with `JavaLogAnalyzer`, feeding failures back to the Coder for up to 2 repair attempts.
   - Unloads the Coder in a `finally` block on exit.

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
