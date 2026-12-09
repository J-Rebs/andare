# Andare

> *"Andare"* — Italian for *"to walk"* (or *"to keep moving forward"*).

**Andare** is a 100% local, zero-API-key coding companion to **Ecco**, built specifically for understanding Java projects, analyzing Java logs & stack traces, applying safe `[y/N]`-approved code edits, verifying builds/tests, and teaching code segments in **Helper Mode**.

The goal is simple: delegate routine coding, debugging, and codebase exploration to local models on your own laptop, and save cloud models for architectural problems that truly need them.

---

## Core Design Principles

1. **100% Local, Zero API Keys Ever:** Talks only to local [Ollama](https://ollama.com/) (auto-started and cleanly stopped on exit) or a local OpenAI-compatible server (`llama-server`, LM Studio). Never accepts or sends API keys.
2. **4-Stage `LFM3-1.7B` Deterministic Pipeline (8 GB Apple Silicon Default, 0s Swap):**
   - **Stage 1 — Deterministic AST Repo Map + Okapi BM25 Slicing (0 LLM tokens, `< 50 ms`):** Uses JDK 21's built-in `JavacTask` + `TreeScanner` + `SourcePositions` ([JavaAstRepoMapper.java](src/main/java/com/andare/lang/java/JavaAstRepoMapper.java)) to extract class/method signatures, field declarations, and `implements`/`calls:` edges, then slices to the top 9 most relevant classes (`~300–450` tokens) via Okapi BM25 + 1-hop collaborator closure.
   - **Stage 2 — Grammar-Constrained File & Anchor Routing (`liquid` — `LFM3-1.7B`, `think: false`):** Uses Ollama's JSON Schema `format` sampler (`num_predict=180`) to route 1–3 ordered file edits (dependency/new files first, callers second) or trigger `ask_user` when ambiguous.
   - **Stage 3 — AST `SourcePositions` Character-Offset Splicing + `< 10 ms` `JavacTask` Gate:** Generates structured JSON edits (`REPLACE_SYMBOL`, `INSERT_MEMBER`, `REPLACE_LINES`, `NEW_FILE`) spliced deterministically by [JavaAstSplicer.java](src/main/java/com/andare/lang/java/JavaAstSplicer.java) — zero verbatim `SEARCH` matching required — auto-heals syntax errors in memory before showing the `[y/N]` unified diff, and propagates newly created signatures across multi-file steps.
   - **Stage 4 — Build/Test Verification & Enclosing-Symbol Repair:** Runs `[y/N]`-approved `mvn test` / `gradle test`, maps any compiler or test failure back to its exact enclosing AST method, and repairs that method automatically.
3. **First-Class Java Support Today, Extensible Tomorrow:** Powered by a `LanguagePack` SPI (`com.andare.lang.LanguagePack`) + `ServiceLoader`, with `JavaLanguagePack` built in for Maven, Gradle, Java 21 syntax, stack traces, `javac` diagnostics, and Surefire test failures.
4. **Human-in-the-Loop Safety:** Every edit previews a colorized unified diff and asks `Allow? [y/N]`, keeps an `/undo` stack, guards against workspace path escapes, and requires `[y/N]` before running builds, tests, or shell commands.
5. **Helper / Mentor Mode (`/helper`, `/explain`):** Strictly read-only mode (no edit tools attached) that builds a grounded study packet (source lines, imports, callers, matching unit test) and explains code segments to help you code on your own.
6. **Explicit Scope Boundary (No Auto-Commits or Auto-Changelogs):** By design, Andare stops after `[y/N]`-approved edits and build/test verification. It does **not** automatically update project changelogs or create `git commit`s—leaving final diff review, changelog entries, and commits to you (or an outer assistant).

---

## Curated Local Model Presets

| Preset | Model ID | Approx Size | Best For |
| :--- | :--- | :--- | :--- |
| `ministral` (8 GB Default — Planner & Coder) | `hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M` | ~2.15 GB | Reliable Java 21 routing, AST splicing, & `/helper` walkthroughs (0s swap) |
| `liquid` / `liquid-fast` | `hf.co/LiquidAI/LFM3-1.7B-GGUF:Q4_K_M` | ~1.02 GB | 100% Metal GPU (`num_gpu=99`, `num_ctx=4096`), fastest narrow edits (`/use liquid-fast`) |
| `liquid-big` (`liquid-2.6b`) | `hf.co/LiquidAI/LFM2-2.6B-GGUF:Q4_K_M` | ~1.46 GB | Bigger Metal-resident Liquid model (`/use liquid-big`) |
| `liquid-8b` | `hf.co/LiquidAI/LFM2.5-8B-A1B-GGUF:Q4_K_M` | ~4.81 GB | Liquid 8B-A1B MoE (1B active params; best on 16 GB+, CPU mmap on 8 GB) |
| `liquid-1.2b` | `hf.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF:Q4_K_M` | ~0.68 GB | Ultra-light 1.2B Liquid model on Metal GPU |
| `qwen` | `qwen2.5-coder:3b` | ~1.93 GB | Purpose-built Qwen2.5-Coder 3B on Metal GPU for 8 GB Macs (`/use qwen`) |
| `qwen-7b` | `qwen2.5-coder:7b` | ~4.68 GB | Strong Qwen2.5-Coder 7B for 16 GB+ (CPU mmap on 8 GB) |
| `ministral-reasoning` | `hf.co/mistralai/Ministral-3-3B-Reasoning-2512-GGUF:Q4_K_M` | ~2.00 GB | Optional `[THINK]` reasoning coder on Metal GPU |
| `codestral-local` | `hf.co/viniciusianni/Mamba-Codestral-7B-v0.1-Q4_K_M-GGUF` | ~3.86 GB | Local Mamba-Codestral 7B via CPU `mmap` (best with heavy apps closed on 8 GB) |
| `mellum` (16 GB Coder default) | `hf.co/JetBrains/Mellum2.1-12B-A2.5B-Instruct-GGUF:MXFP4_MOE` | ~6.55 GB | JetBrains Mellum 2.1 MoE (2.5B active params) |
| `mellum-thinking` | `hf.co/JetBrains/Mellum2.1-12B-A2.5B-Thinking-GGUF:MXFP4_MOE` | ~6.55 GB | Deeper step-by-step reasoning before coding |
| `codestral-22b` (24 GB+ default) | `codestral:22b` | ~13.30 GB | Full 22B local Codestral on 24 GB+ machines |

Switch both Planner & Coder anytime with `/use ministral` (or `/use liquid`), or switch Coder only with `--coder-preset mellum` / `/coder mellum`.

---

## Prerequisites

- **Java 21+** and **Maven 3.9+**
- **[Ollama](https://ollama.com/)** installed (`brew install ollama`) for model-backed runs (offline `--structure` and `--log` inspection work even without Ollama).

---

## Quick Start

```bash
# 1. Print ultra-dense deterministic AST repo map offline (0 LLM tokens, < 50 ms)
./andare --project ../ecco --map

# 2. Inspect a Java project's structure offline (instant, no LLM needed)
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
| `/map` | Print the deterministic ultra-dense AST Repo Map (0 LLM tokens, `< 50 ms`, ranked by hub centrality) |
| `/symbol <Class[#method]>` | Read and pin a class or method with exact line numbers |
| `/file <path> [start-end]` | Read and pin a file slice |
| `/log <path> [ERROR\|WARN]` | Parse stack traces / compiler errors and resolve workspace files |
| `/explain [target\|repo]` | Helper Mode walkthrough (`Class#method`, or whole-repo AST architecture + prompting guide) |
| `/overview` | Explain repo architecture & exact `Class#method` anchors to write better `/code` prompts |
| `/helper [on\|off]` | Toggle Helper / Mentor Mode |
| `/plan <task>` | Run the Planner model only (no file edits) |
| `/code <task>` | Run Planner -> Coder -> `[y/N]` unified diff -> `[y/N]` build/test verification |
| `/test [TestClass]` | Run `mvn test` / `gradle test` after `[y/N]` approval |
| `/undo` | Revert the most recent applied edit |
| `/use <preset\|model>` | Switch **both** Planner & Coder (e.g. `/use liquid`, `/use ministral`) with 0s swap |
| `/planner <model>` | Switch Planner model |
| `/coder <preset\|model>` | Switch Coder preset (`liquid`, `liquid-2.6b`, `ministral`, `codestral-local`, `mellum`, etc.) |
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
