# Andare

> *"Andare"* — Italian for *"to walk"* (or *"to keep moving forward"*).

**Andare** is a 100% local, zero-API-key coding companion to **Ecco**, built specifically for understanding Java projects, analyzing Java logs & stack traces, applying safe `[y/N]`-approved code edits, verifying builds/tests, and teaching code segments in **Helper Mode**.

The goal is simple: delegate routine coding, debugging, and codebase exploration to local models on your own laptop, and save cloud models for architectural problems that truly need them.

---

## Core Design Principles

1. **100% Local, Zero API Keys Ever:** Talks only to local [Ollama](https://ollama.com/) (auto-started and cleanly stopped on exit) or a local OpenAI-compatible server (`llama-server`, LM Studio). Never accepts or sends API keys.
2. **Dual-Model Local Orchestration (`Ministral` + `Ministral Reasoning` / `Codestral` / `JetBrains Mellum`):**
   - **Planner (`Ministral 3B Instruct`, ~2.15 GB):** Fast project exploration, log triage, coding plans, and Helper Mode walkthroughs on Metal GPU.
   - **Coder (`Ministral 3B Reasoning` on 8 GB, `JetBrains Mellum 2.1` on 16 GB, `Codestral` on 24 GB+):** Focused code generation & repair.
   - **RAM-Safe Sequential Swap:** On `<= 12 GB` RAM machines (like an 8 GB Apple Silicon Mac), Andare unloads the Planner (`keep_alive: 0`) before loading the Coder so two models never fight for unified memory.
3. **First-Class Java Support Today, Extensible Tomorrow:** Powered by a `LanguagePack` SPI (`com.andare.lang.LanguagePack`) + `ServiceLoader`, with `JavaLanguagePack` built in for Maven, Gradle, Java 21 syntax, stack traces, `javac` diagnostics, and Surefire test failures.
4. **Human-in-the-Loop Safety:** Every edit previews a colorized unified diff and asks `Allow? [y/N]`, keeps an `/undo` stack, guards against workspace path escapes, and requires `[y/N]` before running builds, tests, or shell commands.
5. **Helper / Mentor Mode (`/helper`, `/explain`):** Strictly read-only mode (no edit tools attached) that builds a grounded study packet (source lines, imports, callers, matching unit test) and explains code segments to help you code on your own.
6. **Explicit Scope Boundary (No Auto-Commits or Auto-Changelogs):** By design, Andare stops after `[y/N]`-approved edits and build/test verification. It does **not** automatically update project changelogs or create `git commit`s—leaving final diff review, changelog entries, and commits to you (or an outer assistant).

---

## Curated Local Model Presets

| Preset | Model ID | Approx Size | Best For |
| :--- | :--- | :--- | :--- |
| `ministral` (Planner default) | `hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M` | ~2.15 GB | Fast planning, tool routing, Helper Mode (Metal GPU) |
| `ministral-reasoning` (8 GB Coder default) | `hf.co/mistralai/Ministral-3-3B-Reasoning-2512-GGUF:Q4_K_M` | ~2.00 GB | Fast 8 GB reasoning coder (~25–35 tok/s on Metal GPU, zero SSD swap) |
| `codestral-local` | `hf.co/viniciusianni/Mamba-Codestral-7B-v0.1-Q4_K_M-GGUF` | ~3.86 GB | Local Mamba-Codestral 7B via CPU `mmap` (best with heavy apps closed on 8 GB) |
| `mellum` (16 GB Coder default) | `hf.co/JetBrains/Mellum2.1-12B-A2.5B-Instruct-GGUF:MXFP4_MOE` | ~6.55 GB | JetBrains Mellum 2.1 MoE (2.5B active params) |
| `mellum-thinking` | `hf.co/JetBrains/Mellum2.1-12B-A2.5B-Thinking-GGUF:MXFP4_MOE` | ~6.55 GB | Deeper step-by-step reasoning before coding |
| `codestral-22b` (24 GB+ default) | `codestral:22b` | ~13.30 GB | Full 22B local Codestral on 24 GB+ machines |

Switch presets anytime with `--coder-preset mellum` on startup or `/coder mellum` inside a session.

---

## Prerequisites

- **Java 21+** and **Maven 3.9+**
- **[Ollama](https://ollama.com/)** installed (`brew install ollama`) for model-backed runs (offline `--structure` and `--log` inspection work even without Ollama).

---

## Quick Start

```bash
# 1. Inspect a Java project's structure offline (instant, no LLM needed)
./andare --project ../ecco --structure

# 2. Analyze a Java log / stack trace offline & resolve frames to project files
./andare --project ../ecco --log app.log

# 3. Start an interactive coding session
./andare --project ../ecco

# 4. Switch Coder to JetBrains Mellum 2.1
./andare --project ../ecco --coder-preset mellum

# 5. Delegate a one-shot coding task (with [y/N] diff & test approval)
./andare --project ../ecco -t "Add null check in CliConfig and run tests"

# 6. Helper Mode: learn how a class or method works without editing files
./andare --project ../ecco --explain ChatCli#handleUserMessage
```

---

## Interactive Slash Commands

| Command | Description |
| :--- | :--- |
| `/structure` | Show build system, Java version, dependencies, packages, classes, and test pairings |
| `/symbol <Class[#method]>` | Read and pin a class or method with exact line numbers |
| `/file <path> [start-end]` | Read and pin a file slice |
| `/log <path> [ERROR\|WARN]` | Parse stack traces / compiler errors and resolve workspace files |
| `/explain [target]` | Helper Mode walkthrough (Role, Walkthrough, Java Concepts, Watch-outs, Try It Yourself) |
| `/helper [on\|off]` | Toggle Helper / Mentor Mode |
| `/plan <task>` | Run the Planner model only (no file edits) |
| `/code <task>` | Run Planner -> Coder -> `[y/N]` unified diff -> `[y/N]` build/test verification |
| `/test [TestClass]` | Run `mvn test` / `gradle test` after `[y/N]` approval |
| `/undo` | Revert the most recent applied edit |
| `/planner <model>` | Switch Planner model |
| `/coder <preset\|model>` | Switch Coder preset (`codestral-local`, `mellum`, `mellum-thinking`, `codestral-22b`) or model ID |
| `/models` | List curated presets and locally installed models |
| `/status` | Show active project, language pack, models, RAM swap state, and undo stack |

---

## Documentation & Tests

- [docs/architecture.md](docs/architecture.md) — dual-model swap, `LanguagePack` SPI, Java parsers, diff/undo pipeline, and Helper Mode.
- [docs/extending-languages.md](docs/extending-languages.md) — how to add Python, Go, Rust, or TypeScript via `LanguagePack`.
- [docs/changelog.md](docs/changelog.md) — running log of architectural changes, model presets, and local-inference findings.

Run the offline test suite anytime:

```bash
mvn test
```
