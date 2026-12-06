# Extending Andare to Other Languages

Andare starts with first-class **Java** support (`JavaLanguagePack`), while isolating all language-specific parsing and build tooling behind `com.andare.lang.LanguagePack`.

## Implementing a New `LanguagePack`

1. Implement `com.andare.lang.LanguagePack`:
   - `id()`: short lowercase identifier (e.g., `"python"`, `"go"`, `"rust"`).
   - `displayName()`: human-readable label shown in the startup banner.
   - `fileExtensions()`: extensions matched by `LanguageRegistry.findForFile` (e.g., `Set.of(".py")`).
   - `detectProject(Path root)`: return `true` when build manifests or source files exist (e.g., `pyproject.toml`, `go.mod`, `Cargo.toml`).
   - `analyzeProject(Path root)`: return a `ProjectStructure` with build system, runtime version, dependencies, packages/modules, symbols, entrypoints, and test pairings.
   - `parseFile(Path file, String content)`: return `List<SourceSymbol>` with exact 1-based `startLine` and `endLine`.
   - `parseLog(String logContent, Path projectRoot)`: parse language-specific tracebacks/compiler errors into `List<LogIssue>` and resolve stack frames back to workspace files.
   - `defaultBuildCommand(Path root)` and `defaultTestCommand(Path root, String targetTest)`: return the build/test command lines (e.g., `List.of("pytest")` or `List.of("go", "test", "./...")`).

2. Register your pack in either of two ways:
   - **Direct registration:** call `languageRegistry.register(new PythonLanguagePack())`.
   - **Zero-edit plugin via `ServiceLoader`:** add `META-INF/services/com.andare.lang.LanguagePack` containing the fully qualified class name of your `LanguagePack` implementation. `LanguageRegistry` loads it automatically at startup.

No changes are required in `DualModelOrchestrator`, `CodeExplainer`, `EditFileTool`, `AndareCli`, or `ModelClient`.
