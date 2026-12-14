# Andare v2 Experiments Log

A chronological benchmark log tracking local model accuracy, latency, token throughput, and failure modes across Andare v2 changes—kept alongside [changelog.md](changelog.md) to inform both engineering decisions and blog posts.

---

## 2026-12-14 — Local Model Matrix on `ecco` (53 Java files, 8 GB Apple Silicon) `[blog-topic]`

- **Test rig**: 8 GB Apple Silicon Mac, Ollama (`num_ctx=4096`), Andare v2 (`main` commit `55578ac`).
- **Baseline conditions**: Phase A disk index pre-warmed by `LFM2.5-1.2B-Instruct-GGUF:Q4_K_M` (`CACHE HIT`, `0` scout calls across all `53` discovered source files). Real build gate: `mvn -B --no-transfer-progress test-compile` inside an atomic rollback wrapper (`os.utime` preserves `mtime`).
- **Tasks**:
  - `/delight`: `"Add a /delight slash command that prints a fun ASCII art surprise"`
  - `/color`: `"Add a /color slash command that lets the user change the terminal text color (green, cyan, yellow, or reset)"`

### Run Matrix

| Setup (`--locator` + `--coder`) | Task | Wall Time | Gen Speed | Locate Result | Build Gate | Outcome / Exact Notes |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **`Ministral-3-3B` only** (`hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M`) | `/color` | **28.5s** | 30.2–36.1 tok/s | **`ChatCli.java L951-L1025`** | **PASS (1st shot)** | Zero model swap. `INSERT_AFTER L987` + clean 19-line `case "/color" -> { ... }` handling `green`/`cyan`/`yellow`/reset (`\u001B[32m`/`36m`/`33m`/`0m`). |
| **`Ministral-3-3B` + `Qwen2.5-Coder-3B`** | `/delight` | **29.0s** | 26.9–39.3 tok/s | **`ChatCli.java L951-L1025`** | **PASS (1st shot)** | `INSERT_AFTER L967` + `case "/delight" -> out.println("* * * ...")`. Applied, packaged (`mvn -q package -DskipTests`), and executed `/delight` cleanly in `ecco`. |
| **`Qwen2.5-Coder-3B` only** (`qwen2.5-coder:3b`) | `/color` | 25.4s | 36.6–46.4 tok/s | Missed (`ChatCli.java L1261-L1335`) | **FAIL (0/2)** | Routed `com/ecco` -> `ChatCli.java`, missed `pick-chunk` (`L1261-L1460` instead of `L901-L1100`), anchored `L1287`, emitted just `}` (`6` tok). |
| **`Phi-4-Mini` only** (`phi4-mini:latest`) | `/color` | 24.0s | 25.0–29.1 tok/s | Missed (`ToolPlugin.java L1-L30`) | **FAIL (0/2)** | Missed `pick-dir` (`tools/plugin`), anchored `INSERT_BEFORE L1` (above `package`), emitted legacy `case "/color": out.println(...)` with no ANSI codes. |
| **`LFM2-2.6B` only** (`hf.co/LiquidAI/LFM2-2.6B-GGUF:Q4_K_M`) | `/color` | 30.2s | 23.1–34.9 tok/s | Missed (`LocalRuntime.java L1-L29`) | **FAIL (0/2)** | Missed `pick-dir` (`runtime`), anchored outside `interface` (`startLine: 31`), invented `out.readLine(...)`, used invalid `\e` Java escapes (`\e[32m`, `\e[02M`). |
| **`LFM3-1.7B` only** (`hf.co/LiquidAI/LFM3-1.7B-GGUF:Q4_K_M`) | `/color` | 27.3s | 40.9–55.2 tok/s | Missed (`L1-L75` fallback) | **Aborted (empty)** | Every call hit token cap (`48`/`64`/`512` tok) with empty `content` because Ollama enabled `thinking` without `"think": false`. |
| **`Gemma-3-4B` only** (`gemma3:4b`, 3.4 GB) | `/color` | 86.6s | 22.0–31.3 tok/s | **`ChatCli.java L951-L1025`** | **FAIL (0/2)** | Routing & anchor (`INSERT_AFTER L968`) were 100% accurate, but `generate_code` & `repair` copied line-numbered existing cases (` 968: ...`) until hitting the 512-tok cap. |

### Key Findings
1. **Best setup so far — `Ministral-3-3B` solo (`28.5s`, 1st-shot pass) or `Ministral-3-3B` + `Qwen2.5-Coder-3B` (`29.0s`, 1st-shot pass):** Once v2 removed JSON string code escaping and split editing into `pick_anchor` + raw fenced code, `Ministral-3-3B` handled *both* enum routing and clean Java code generation solo—matching `Ministral + Qwen` with zero model swaps.
2. **Routing accuracy separates the field:** `Ministral-3-3B` and `Gemma-3-4B` both achieved 100% locate accuracy (`ChatCli.java L901-L1100` → `L951-L1025`), whereas `Qwen2.5-Coder-3B`, `Phi-4-Mini`, `LFM2-2.6B`, and `LFM3-1.7B` all missed `pick-dir` or `pick-chunk` on `/color`.
3. **Thinking-capable models need explicit `"think": false`:** `LFM3-1.7B` runs fast (`41–55 tok/s`) but burns short `max_tokens` budgets inside Ollama's `message.thinking` field unless `"think": false` is sent in `/api/chat`.
4. **`Gemma-3-4B` routing vs. line-number echo:** `Gemma-3-4B` locates accurately and picks valid anchors, but needs stronger prompting/stripping against echoing numbered lines (`968: ...`) in raw code turns—and runs ~3x slower (`86.6s`) when hitting `512`-token loops.

### Next Experiments Queue
- **`gemma4:e4b`** (~6.6 GB download, PLE ~4B effective params, native agentic/structured support) solo — requires freeing disk space from older unused Ollama models first (`6.6 GiB` currently free on `/`).
- **`gemma4:e2b`** (~4.6 GB download, PLE ~2.3B effective params) solo for speed/accuracy vs `gemma3:4b` and `Ministral-3-3B`.
- **`LFM3-1.7B`** re-test after adding `"think": false` in `src/andare/ollama.py`.

---

## 2026-12-14 — Remote-to-Local Delegation Token Savings (`andare mcp`) `[blog-topic]`

- **Architecture tested**: Stdlib Python JSON-RPC 2.0 MCP stdio server (`./andare mcp`, registered in `~/.gemini/config/mcp_config.json`) exposing `andare_index`, `andare_locate`, `andare_summarize`, and `andare_edit`. Defaults updated to `Ministral-3-3B` solo (`DEFAULT_CODER_MODEL = DEFAULT_LOCATOR_MODEL`) with `"keep_alive": "15m"` so Metal GPU memory stays warm across calls.
- **Session measured**: Single live `./andare mcp` subprocess running 4 sequential calls against `/tmp/ecco-v2-test` (`53` cached Java files, `0` scout calls, `47s` total). Token estimates use `chars / 4`.

### Measured Token & Latency Table

| MCP Tool / Workflow | Baseline Without Andare | MCP Payload Returned | Est. Remote Token Reduction | Wall Time | Accuracy / Verification |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`andare_locate` (1st call)** (`"Where are slash commands parsed and dispatched?"`) | `86,952` chars (`~21,738` tok full `ChatCli.java`; `34,635` chars / `~8,659` tok for 1st 800 lines, which still misses L962) | `3,924` chars (`~981` tok incl. 75-line numbered window) | **95.5%** vs full file (**88.7%** vs 1 chunk) | `11.38s` | **HIT:** exact `ChatCli.java L951-L1025` (`handleCommand`) |
| **`andare_locate` (2nd call, warm)** (`"Where is /help printed?"`) | `86,952` chars (`~21,738` tok) | `4,249` chars (`~1,062` tok) | **95.1%** | `7.44s` *(35% faster warm)* | **MISS:** picked `L666-L740` instead of `printHelp` (`L1801+`) — shows locate works best when cue words (`slash command`) match tags (`[switch; commands:]`) |
| **`andare_summarize`** (`mvn test` log: 65/65 passing) | `4,587` chars (`70` lines, `~1,147` tok) | `277` chars (`~69` tok; 4 bullets) | **94.0%** | `4.75s` | Captured pass status & 2.19s build time cleanly (`LFM2.5-1.2B` omitted exact test count `65`) |
| **`andare_edit` (`apply: false`)** (`/color` command, `Ministral-3-3B` solo warm) | `86,952` chars (`~21,738` tok to read `ChatCli.java` directly) | `1,419` chars (`~355` tok diff + metadata) | **98.4%** | `23.45s` | **VERIFIED:** `mvn -B test-compile` passed on 1st shot (`0` repair turns), file left clean |

### Practical Takeaways for Remote-to-Local Delegation
1. **Where the real token savings are:** Returning a 75-line located window (`~981` tok), 4-bullet build summary (`~69` tok), or verified 19-line unified diff (`~355` tok) instead of full 1,890-line Java files or raw Maven logs consistently cuts remote context ingestion by **89%–98%** for ~5–23s of free local compute.
2. **Where to stay cautious:** `andare_locate` is reliable when symbol/cue words appear in `.toc.txt` (`"slash commands"` -> `L951-L1025`), but secondary queries (`"Where is /help printed?"`) can still misroute; and `LFM2.5-1.2B` summarization compresses logs aggressively but can drop specific integers unless regex-extracted or verified.

---

## 2026-12-14 — Real-World `andare` MCP Usage Audit During Ecco v2 Build `[blog-topic]`

- **Task audited**: Full ground-up redesign and build of Ecco v2 (native SwiftUI macOS app + bundled `llama-server`, `23` new files, `2,929` lines added on `ecco` branch `v2`, commits `bfd1e5d` and `8ed8fa9`), executed immediately after registering `andare` MCP globally and enabling the local-delegation rule.
- **Data source**: Full session transcript audit (`transcript.jsonl`, lines `1275–1387`, covering the entire Ecco v2 build).

### Quantified Usage & Savings

| Metric | Measured Value | Notes |
| :--- | :--- | :--- |
| **`andare` MCP calls (`call_mcp_tool`)** | **`0`** | `andare_index`: `0`, `andare_locate`: `0`, `andare_summarize`: `0`, `andare_edit`: `0` |
| **Remote tokens saved by Andare** | **`0` tokens (`0%`)** | No local delegation occurred during the Ecco v2 build |
| **Built-in tool calls used instead** | `22` `run_command`, `7` `write_file` turns (`23` new files / `2,929` lines), `3` `edit_file` | All authoring, edits, and build checks stayed remote |
| **Realistic missed-savings ceiling (on this task)** | **~`1,500–3,000` tokens** | Mainly `andare_summarize` on the `12,931`-byte (`~3,233` tok) Swift JIT linker failure log (`task-1361`) and truncated git diff outputs (`17.9 KB` / `20.7 KB`), which the harness already middle-truncated |

### Why It Saved `0` Tokens (Root Causes)
1. **Greenfield multi-file creation (primary structural mismatch):** Ecco v2 created `23` brand-new files from scratch (`2,929` lines). Andare v2's MCP tools (`andare_index`, `andare_locate`, `andare_edit`) are designed for navigating and patching *existing* codebases, not scaffolding new multi-file apps.
2. **Missing Swift support in Andare v2:** `".swift"` is not in `SUPPORTED_EXTS` (`src/andare/index.py`), and `detect_verify_command` (`src/andare/verify.py`) only auto-detects `pom.xml`, `gradlew`, and `.py`—not `Package.swift` or `scripts/build.sh`. Even the 1 Swift code edit (`LlamaRuntimeManager.swift`) could not have been indexed or build-gated by Andare as shipped.
3. **Lazy-MCP friction vs. small log payoff:** `andare` tools are lazy-loaded (requiring schema reads before `call_mcp_tool`), and the few verbose outputs (`task-1361` linker failure, `git diff`) were already truncated by the harness—so the agent defaulted to built-in tools instead of invoking `andare_summarize`.

### Takeaway & Next Upgrade
- **Benchmark vs. reality:** Controlled MCP delegation on an existing 53-file Java repo saved **89%–98%** of remote tokens per call (`~20k+` tok avoided per large file), whereas a greenfield rewrite in an unsupported language (`Swift`) saved **0%**.
- **To unlock real savings on Ecco v2 going forward (now that it is an existing 16-file Swift repo):**
  1. Add `".swift"` to `SUPPORTED_EXTS` in `src/andare/index.py`.
  2. Add `scripts/build.sh` / `Package.swift` auto-detection to `detect_verify_command` in `src/andare/verify.py`.

### Follow-Up Re-Assessment (Post-Swift Upgrade & Ecco Model Update)
- **Calls across follow-up turns** (adding Swift support to `andare`, removing Qwen from `ecco`, updating docs/cask/release): **`0` `andare` MCP calls -> `0` additional tokens saved (`0%` cumulative real-world savings across the entire Ecco v2 session)**.
- **Why it still saved `0` tokens even after adding Swift support:**
  1. **Modular file sizes & multi-file scope:** In Ecco v2, `14` of `16` Swift files are `49–252` lines (`ModelCatalog.swift` is `94` lines; only `ChatView.swift` at `378L` and `AppViewModel.swift` at `429L` exceed `300L`), and removing Qwen was a coordinated 4-file edit (`ModelCatalog.swift`, `SPEC.md`, `README.md`, `main.swift`) — well below the `>300`-line single-file threshold where local delegation beats built-in `read_file`/`edit_file`.
  2. **Live MCP process reload boundary:** Any `andare` MCP subprocess started earlier in the session holds pre-Swift Python modules in memory until reloaded/restarted.
  3. **Clear ROI boundary discovered:** `andare` MCP delivers huge measured savings (**89%–98%**) on **large, unfamiliar single files (`>300–1,800+` lines)** and **verbose >100-line logs**, and **0% savings** on greenfield scaffolding, small modular files (`<250L`), or multi-file doc+code edits.

---

## 2026-12-14 — Deterministic Exploration & Pre-Filtered Command Runner (`andare_outline`, `andare_read_symbol`, `andare_run`) `[blog-topic]`

- **Motivation**: `andare_summarize` previously ran *after* `run_command` had already polluted remote context, and `andare_locate` spent `7–11s` of 3B inference per query. Adding zero-LLM `andare_outline` + `andare_read_symbol` and pre-filtered `andare_run` eliminates both bottlenecks.
- **Session measured**: Live 5-call `./andare mcp` stdio subprocess benchmark against `/Users/joe/Documents/projects/ecco` (branch `v2`, 15 non-test Swift files under `Sources/`, `2,474` lines total). Token estimates use `chars / 4`.

### Live Multi-Turn Benchmark Table (`ecco` SwiftUI Repo)

| Turn / MCP Tool Call | Baseline Without Andare | MCP Payload Returned | Est. Remote Token Reduction | Wall Time | Accuracy / Verification |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Turn 1: `andare_outline`** (`Sources/`) | `99,756` chars (`~24,939` tok across `15` Swift files / `2,474L`) | `3,916` chars (`~979` tok) | **96.1%** | **`9.0 ms`** | Mapped all `15` files & declarations (`0` LLM calls) |
| **Turn 2: `andare_read_symbol`** (`AppViewModel.swift`, `sendCurrentMessage`) | `15,839` chars (`~3,960` tok full `429L` file) | `1,993` chars (`~498` tok) | **87.4%** | **`1.7 ms`** | Exact `L245-L286` slice (`+2` context lines) |
| **Turn 3: `andare_read_symbol`** (`ChatView.swift`, `MessageBubbleView`) | `15,598` chars (`~3,900` tok full `378L` file) | `5,284` chars (`~1,321` tok) | **66.1%** | **`1.3 ms`** | Exact `L218-L316` slice (`+2` context lines) |
| **Turn 4a: `andare_run`** (`git log -p -n 3`, `195` raw lines) | `12,576` chars (`~3,144` tok raw diff output) | `1,834` chars (`~458` tok) | **85.4%** | **`12.7 ms`** | `filtered: true`; highlights + tail preserved, raw log saved |
| **Turn 4b: `andare_run`** (`bash scripts/build.sh --test`, `11` raw lines) | `406` chars (`~102` tok) | `549` chars (`~137` tok) | **`-35.2%`** *(short-log JSON tax)* | `4,097.9 ms` | `exitCode: 0`, `filtered: false` (all `11` lines inline) |
| **Cumulative Total (5 turns)** | **`144,175` chars (`~36,044` tok)** | **`13,576` chars (`~3,394` tok)** | **90.6%** (`~32,650` tok saved) | **`4,122.6 ms`** (`24.7 ms` excl. `swiftc`) | **100% deterministic accuracy** |

### Key Takeaways
1. **Deterministic beats local-LLM guessing for structure & commands:** `andare_outline` + `andare_read_symbol` + `andare_run` delivered **90.6% cumulative remote token reduction** in **`24.7 ms` of tool overhead** (excluding Swift compilation), with zero 3B misrouting risk.
2. **Short command threshold matters:** When a command outputs `<= 40` lines and `<= 2,500` chars (like `scripts/build.sh --test`'s `11` lines), `andare_run`'s JSON wrapper adds ~`35` tokens (`-35.2%`). Real savings kick in on verbose >40-line diffs, test logs, and compiler traces (**85.4%+**).

