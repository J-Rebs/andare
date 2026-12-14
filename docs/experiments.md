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

---

## 2026-12-14 — Real-World Efficient Mode + Andare MCP Audit on Ecco Chat Retention Feature `[blog-topic]`

- **Task audited**: Implementing 30-chat retention cap, old-chat deletion UI/bulk cleanup, and unit test #11 in `/Users/joe/Documents/projects/ecco` (`6` files edited, `+27,430` net chars added across `ConversationStore.swift`, `AppViewModel.swift`, `MainWindowView.swift`, `ChatView.swift`, `SettingsView.swift`, `EccoTests/main.swift`), running `./scripts/build.sh --test`, and rebuilding `dist/Ecco.app` via `./scripts/bundle_app.sh`.
- **Configuration**: `efficient-mode` plugin enabled (`strictHooks: true`, `largeFileLineThreshold: 250`, `compactStepThresholds: [45, 75, 110]`), `andare` MCP server (`andare_outline`, `andare_read_symbol`, `andare_run`).
- **Data source**: Full API + tool payload audit of `transcript_full.jsonl` (conversation `3d3dba7b-10d2-48b6-b317-c97a2586b2cb`, steps `0–72`, excluding subsequent meta-analysis steps `73+`), with exact pre-session file sizes reconstructed via `current_disk_chars - exact_edit_delta` and cross-checked against pre-edit `andare_outline` line counts (step `7`). Token conversions from character counts use `chars / 4`; model input/cache/output counts are exact API telemetry.

### Session-Level API Token Telemetry (Steps `0–72`)

| Phase / Event | Models / Turns | Uncached Input | Cache Read | Output | Peak / Context Trajectory & Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Pre-compact feature build + Q&A** (steps `0–61`) | `15` turns (`10` `gemini-4-neon-high`, `5` `gemini-4-hydrogen-high`) | `157,842` | `619,072` | `31,119` | `776,914` total input processed; peak context `83,080` tok at step `61` |
| **`/compact` impact** (`PreInvocation` nudge at step `57`; `/compact` at step `62`) | Step `61` -> Step `65` | — | — | — | Active context dropped `83,080` -> `17,174` tok (**`-79.3%`**, **`-65,906` tok/turn**) |
| **Post-compact bundle rebuild** (steps `64–72`) | `4` turns (`1` `gemini-4-neon-high`, `3` `gemini-4-hydrogen-high`) | `40,079` | `32,397` | `1,174` | `72,476` total input processed vs `~332,000+` projected without `/compact` |
| **`PreToolUse` hard redirects** | `0` redirects | `0` | `0` | `0` | All tool routing happened voluntarily from the `PreInvocation` playbook |

### Exact Per-File `andare_read_symbol` vs. Pre-Session Full File Size (`12` Inspected Files, `18` Calls)

| File | Lines Read / Pre-Session | Calls | `andare_read_symbol` JSON | Pre-Session Full File | Net Chars Saved | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `Sources/EccoApp/ChatView.swift` | `115 / 532L` | `1` | `5,733` | `21,752` | **`+16,019` (`+73.6%`)** | Partial win |
| `Sources/EccoTests/main.swift` | `238 / 412L` | `3` | `13,586` | `22,375` | **`+8,789` (`+39.3%`)** | Partial win |
| `Sources/EccoCore/Models.swift` | `69 / 308L` | `1` | `2,599` | `9,830` | **`+7,231` (`+73.6%`)** | Partial win |
| `Sources/EccoApp/WelcomeView.swift` | `118 / 295L` | `1` | `6,779` | `12,774` | **`+5,995` (`+46.9%`)** | Partial win |
| `Sources/EccoApp/AppViewModel.swift` | `416 / 500L` | `5` | `19,868` | `19,034` | `-834` (`-4.4%`) | Over-chunked `83%` read |
| `scripts/bundle_app.sh` | `120 / 135L` | `1` | `4,909` | `4,214` | `-695` (`-16.5%`) | Near-full small file |
| `Sources/EccoApp/SettingsView.swift` | `115 / 115L` | `1` | `6,352` | `5,285` | `-1,067` (`-20.2%`) | Full small file |
| `Sources/EccoApp/MainWindowView.swift` | `93 / 93L` | `1` | `4,038` | `3,152` | `-886` (`-28.1%`) | Full small file |
| `Sources/EccoCore/ConversationStore.swift` | `82 / 82L` | `1` | `3,639` | `2,845` | `-794` (`-27.9%`) | Full small file |
| `scripts/build.sh` | `50 / 50L` | `1` | `1,870` | `1,256` | `-614` (`-48.9%`) | Full small file |
| `Sources/EccoApp/EccoApp.swift` | `49 / 49L` | `1` | `1,891` | `1,344` | `-547` (`-40.7%`) | Full small file |
| `Package.swift` | `30 / 30L` | `1` | `1,174` | `750` | `-424` (`-56.5%`) | Full small file |
| **Subtotal: `4` true partial large-file reads (`>250L`)** | `540 / 1,547L` | `6` | **`28,697`** | **`66,731`** | **`+38,034` (`+57.0%`, `~9,509` tok)** | Strong savings on `>250L` files |
| **Subtotal: `7` small/full reads (`<=135L`)** | `539 / 554L` | `7` | `23,873` | `18,846` | `-5,027` (`-26.7%`) | JSON/line-number framing tax |
| **Subtotal: `1` over-chunked large file (`AppViewModel.swift`)** | `416 / 500L` | `5` | `19,868` | `19,034` | `-834` (`-4.4%`) | Cumulative framing on `5` calls |
| **Total (`12` inspected files)** | `1,495 / 2,601L` | `18` | **`72,438`** | **`104,611`** | **`+32,173` (`+30.8%`, `~8,043` tok)** | `14` other repo files (`131,041` chars) skipped via `andare_outline` (out of `235,652` pre-session repo chars / `5,577L`) |

### Complete Overhead & Net Context Ledger (Steps `0–72`)

| Item / Mechanism | Impact (Chars) | Est. Tokens (`chars / 4`) | Avoidable? / Notes |
| :--- | :--- | :--- | :--- |
| **Direct read savings (`12` inspected files)** | **`+32,173`** | **`+8,043`** | `andare_read_symbol` vs pre-session full-file reads |
| `PreInvocation` playbook injection (step `1`) | `-1,731` | `-433` | Required once per session |
| `read_file` on `SKILL.md` (step `4`) | `-3,892` | `-973` | **Avoidable** — redundant with step `1` hook injection |
| `andare_outline` call #1 (step `5`, `25` files, `includeTests: false`) | `-6,754` | `-1,689` | Repo structure scan (`0` LLM tokens) |
| `andare_outline` call #2 (step `7`, `26` files, `includeTests: true`) | `-6,877` | `-1,719` | **Avoidable** — duplicate outline to include tests |
| `PreInvocation` `/compact` nudge (step `57`) | `-411` | `-103` | Triggered `-79.3%` context drop at step `62` |
| `andare_run` JSON wrapper across `6` task commands | `-851` | `-213` | `0/6` filtered (`2,665` raw chars across `3–15` lines/cmd -> `3,516` JSON chars) |
| **Total direct char overhead** | **`-20,516`** | **`-5,129`** | `10,769` chars (`~2,692` tok) directly avoidable (`SKILL.md` + duplicate outline) |
| **Net direct ingestion balance (`12` touched files only, excl. skipped files & `/compact`)** | **`+11,657`** | **`+2,914`** | Rises to **`+27,453` chars (`~6,863` tok)** without `SKILL.md`, duplicate outline, and small-file `andare_read_symbol` framing tax (`5,027` chars) |
| **Post-compact retry tax** (step `68` `andare_run` failure) | — | **`18,149` uncached in + `163` out** | `Command`/`Cwd` casing error after `/compact` dropped inline signatures on `gemini-4-hydrogen-high` |

### Key Findings & Actionable Optimizations
1. **`/compact` cadence was the largest single token saver (`-79.3%` context per turn after step `62`):** Shrinking active context from `83,080` to `17,174` tokens overshadowed every individual tool optimization on multi-turn continuation work.
2. **`andare_read_symbol` shines on true partial reads of `>250L` files (`+57.0%` saved), but hurts small files (`-26.7%`):** On `<=135L` files (`7` files here) and heavily-chunked reads (`AppViewModel.swift` at `83%` across `5` calls, `-4.4%`), JSON/line-number framing costs more than built-in `read_file`.
3. **`andare_run` had `0/6` filtered commands on concise Swift scripts:** Because build/test outputs were only `3–15` lines (`2,665` raw chars total), `andare_run` added a `-851`-char wrapper tax — reinforcing that `andare_run` pays off only on verbose outputs (`>40` lines / `>2,500` chars).
4. **Three concrete `efficient-mode` plugin improvements** (would more than double net direct savings from `+11,657` to `+27,453` chars and eliminate the post-compact retry turn):
   - **Use built-in `read_file` for `< 200L` files:** Align the playbook explicitly with `largeFileLineThreshold: 250` so small files avoid `andare_read_symbol` framing overhead.
   - **Default to one `andare_outline(..., includeTests: true)` call and skip `SKILL.md`:** Once the `PreInvocation` hook injects the playbook, re-reading `SKILL.md` (`-3,892` chars) and running a second outline (`-6,877` chars) are pure duplicate overhead.
   - **Re-inject compact lowercase MCP argument signatures after `/compact`:** Preserving `andare_run(cwd, command, ...)` casing in post-compaction context prevents execution turns from burning a full retry round-trip (`18,149` uncached input + `163` output tokens).

---

## 2026-12-14 — Post-Optimization Efficient Mode + Andare MCP Audit on Ecco Azulejo Theme Redesign `[blog-topic]`

- **Task audited**: Full UI theme redesign of `/Users/joe/Documents/projects/ecco` from `ecco_azulejo_design_system.md` (`1` new file `EccoTheme.swift` `564L` + `9` modified/rewritten files across `EccoCore`, `EccoApp`, `EccoTests`, and `bundle_app.sh`), verified via `./scripts/build.sh --test` (`12/12` passing).
- **Configuration**: Updated `efficient-mode` plugin (`strictHooks: true`, `largeFileLineThreshold: 250`, inline lowercase MCP signatures, no `SKILL.md` re-read, single `includeTests: true` outline, `<200L` built-in `read_file`), `andare` deterministic MCP (`andare_outline`, `andare_read_symbol`, `andare_search`, `andare_run`).
- **Data source**: Full API + tool payload audit of `transcript_full.jsonl` (conversation `cd835742-1224-4d49-b2ee-7d9e3cbc8dec`, steps `0–87`, wall clock `5m 05s`: `22:40:43Z -> 22:45:48Z`, excluding follow-up meta-analysis steps `88+`). Exact pre-session file sizes reconstructed from unmodified disk files, `edit_file` deltas, and saved pre-rewrite step outputs (`steps/{22,23,24}/output.txt` + steps `33`, `53`, `64`). Token conversions from chars use `chars / 4`; API token counts are exact telemetry.

### Session-Level API Token Telemetry (Steps `0–87`)

| Phase / Event | Models / Turns | Uncached Input | Cache Read | Output | Peak / Context Trajectory & Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Planning & investigation** (steps `2–38`) | `8` turns (`gemini-4-neon-high`) | `62,786` | `242,808` (`79.5%` hit) | `19,234` | `305,594` total input; peak context `60,728` tok (step `38`) |
| **Execution & verification** (steps `41–87`) | `13` turns (`gemini-4-hydrogen-high`) | `123,347` | `1,073,250` (`89.7%` hit) | `35,669` | `1,196,597` total input; peak context `109,122` tok (step `87`) |
| **Total task** (steps `0–87`) | `21` turns | **`186,133`** | **`1,316,058`** (`87.6%` hit) | **`54,903`** | `1,502,191` total input processed |
| **`PreToolUse` hard redirects** (steps `15–18`) | `4` redirects -> `2` extra planning turns | `9,152` | `57,418` | `1,276` | Triggered by `read_file` on `4` `>250L` UI views needed in full |
| **`/compact` triggers during task** | `0` triggers | — | — | — | All `88` steps ran in one uninterrupted turn; nudge fired at step `89` |

### Exact Per-File Read Comparison (`13` Inspected Files; `13` Other Repo Files = `2,767L` / `122,053` Chars Skipped via `andare_outline`)

| Group / File | Lines Read / Pre-Session | Calls | Payload Ingested (Chars) | Pre-Session Raw File (Chars) | Net Chars Saved | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `Sources/EccoCore/Models.swift` | `24 / 308L` | `1` *(batch)* | `~880` | `9,835` | **`+8,955` (`+91.1%`)** | Step `11` batch `andare_read_symbol` |
| `Sources/EccoApp/AppViewModel.swift` | `120 / 675L` | `1` *(batch)* | `~5,285` | `26,230` | **`+20,945` (`+79.9%`)** | Step `11` batch `andare_read_symbol` |
| `Sources/EccoTests/main.swift` | `82 / 501L` | `1` | `4,472` | `26,908` | **`+22,436` (`+83.4%`)** | Step `76` `andare_read_symbol` |
| **Subtotal: `3` true partial large-file reads (`andare_read_symbol`)** | `226 / 1,484L` | `2` calls | **`10,637`** | **`62,973`** | **`+52,336` (`+83.1%`, `~13,084` tok)** | Strong savings on targeted slices |
| **Subtotal: `6` small/full files via built-in `read_file` (`<=216L`)** | `574 / 574L` | `6` calls | `23,253` | `20,709` | `0` framing tax | `Package.swift` (`30L`/`750`), `EccoApp.swift` (`49L`/`1,344`), `build.sh` (`50L`/`1,256`), `ModelCatalog.swift` (`94L`/`3,917`), `bundle_app.sh` (`135L`/`4,214`), `SettingsView.swift` (`216L`/`9,228`) |
| **Subtotal: `4` full-file large UI views (`>250L`) hit by `PreToolUse` hard-deny** | `1,389 / 1,389L` | `4` denies + `4` MCP + `5` `read_file` | `76,970` | `57,371` | **`-19,599` (`-34.2%`, `~4,900` tok penalty)** | `MainWindowView.swift` (`283L`/`11,782`), `WelcomeView.swift` (`295L`/`12,774`), `MarkdownResponseView.swift` (`260L`/`10,276`), `ChatView.swift` (`551L`/`22,539`); includes `2,134` deny errors + `471` spill notices + `65,666` double-numbered `steps/{22,23,24}/output.txt` + `3,896` step `33` tail + `4,803` steps `53`/`64` gap reads |

### Complete Overhead & Net Context Ledger (Steps `0–87`)

| Item / Mechanism | Impact (Chars) | Est. Tokens (`chars / 4`) | Notes |
| :--- | :--- | :--- | :--- |
| **Direct partial-read savings (`3` large files)** | **`+52,336`** | **`+13,084`** | `andare_read_symbol` vs full-file reads (`Models.swift`, `AppViewModel.swift`, `EccoTests/main.swift`) |
| `PreInvocation` playbook injection (step `1`, `0` `SKILL.md` reads) | `-1,579` | `-395` | Avoided `-3,892` chars of `SKILL.md` re-read |
| Single `andare_outline(..., includeTests: true)` (step `5`, `26` files / `6,214L`) | `-7,199` | `-1,800` | Avoided duplicate outline (`-6,877` chars); skipped `13` other repo files (`122,053` chars) |
| `3` `andare_search` calls (steps `6`, `12`, `34`) | `-4,716` | `-1,179` | Bounded grouped grep across `Sources/` and `Sources/EccoTests` |
| `4` `andare_run` calls (steps `37`, `79`, `82`, `86`) | `-4,036` | `-1,009` | `0/4` filtered on concise `<=40L` Swift/git outputs |
| `PreToolUse` hook-forced full-view detour penalty (`4` views `>250L`) | **`-19,599`** | **`-4,900`** | Plus `2` extra planning turns (`9,152` uncached in + `1,276` out) |
| **Net direct ingestion balance (`13` inspected files, excl. `122,053` skipped chars)** | **`+15,207`** | **`~3,802`** | Rises to **`+34,806` chars (`~8,702` tok)** without the `>250L` full-view hook collision |

### Key Findings & Actionable Optimizations
1. **All `4` optimizations from the previous audit (`3d3dba7b`) worked cleanly:** `0` `SKILL.md` reads (`+3,892` chars), `1` `andare_outline(includeTests: true)` (`+6,877` chars), direct `read_file` on `6` small files (`<=216L`, eliminating the `-5,027`-char small-file framing tax), and `14/14` first-shot lowercase MCP calls (`0` retry tax vs `18,149` uncached in previously).
2. **True partial reads of large files delivered `+83.1%` (`+52,336` chars / `~13,084` tok):** Targeted slices of `Models.swift`, `AppViewModel.swift`, and `EccoTests/main.swift` saved `52k+` chars, while `andare_outline` avoided reading `13` other repo files (`122,053` chars).
3. **New bottleneck discovered — `PreToolUse` hard-deny (`>250L`) collides with full-file UI rewrites (`>60%` rule):** Denying full `read_file` on `260–551L` views forced batched `andare_read_symbol` outputs (`59.6 KB`) to spill to `.system_generated/steps/*/output.txt`, causing double-numbered `read_file` re-ingestion (`-19,599` chars) and `2` extra planning turns (`9,152` uncached in + `1,276` out). Fix: raise `largeFileLineThreshold` to `400–500L` (or permit full `read_file` once a file is outlined / when `>60%` is needed) and keep `andare_read_symbol` batches under `~10–12 KB` so they stay inline.
4. **Single-turn plan+execute sessions defer `/compact` nudges:** Because `PreInvocation` only fires on user turns, an `88`-step single-turn session climbed to `109,122` tokens peak context before receiving the `/compact` prompt at step `89`.



---

## 2026-12-14 — Autonomous CLI Plan Execution (`andare exec`) with `Ministral-3-3B` `[blog-topic]`

- **Capabilities added**: Full JSON/Markdown plan executor (`./andare exec`), deterministic targeting (`--file`, `--symbol`, `--lines`, `--search`), `replace_window` for small symbol targets, deterministic `replace`/`create`/`delete`/`command` steps, atomic pre-run backups (`--dry-run`, `--rollback-on-fail`, `--resume`, `--background`), cross-file final-verify repair, local `./andare plan` generator, and zero-LLM CLI subcommands (`outline`, `read`, `search`, `run`).
- **Live benchmark task**: 3-step multi-file Python feature plan in a temporary repo (`179L` `src/router.py` + `src/config.py` + `tests/test_router.py`), executed end-to-end by `Ministral-3-3B` (`num_ctx=8192`, `think=false`):
  1. `create src/slugs.py` — generate `slugify(text: str) -> str` from scratch (`py_compile` verified).
  2. `replace src/config.py` — deterministic version bump `1.0.0` → `1.1.0` (`0` LLM calls).
  3. `edit src/router.py#dispatch_command` — wire `/slug` command with `context: ["src/slugs.py:slugify"]`.
  4. Final verification: `PYTHONPATH=. python3 -m unittest discover -s tests -v`.

### Before vs. After Optimization (`Ministral-3-3B` Live Runs)

| Run / Optimization | Wall Time | Local LLM Calls | Local Tokens (In / Out) | Final Verify | Est. Remote Token Savings | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **Baseline (`pick_anchor` + 4-line pre-symbol context)** | `55.2s` | `3` | `1,319` / `218` | **FAIL** (`test_router`) | `~66%` | `pick_anchor` anchored `INSERT_BEFORE` above `def`, duplicating `dispatch_command` |
| **Tight symbol window + `ENV=` fix + `unittest` trace filter** | `35.5s` | `7` (`3` repairs) | `6,422` / `420` | **FAIL** (`ImportError`) | `~58%` | `INSERT_BEFORE L166` still duplicated `def`; `unittest/loader.py` frames hid real syntax error |
| **Final (`replace_window` on `symbol <=60L` + filtered tracebacks)** | **`9.97s`** | **`2`** (`0` repairs) | **`832` / `183`** | **PASS (1st shot)** | **`71%`** (`2,210` → `650` tok) | `step-1` (`3.98s`), `step-2` (`0.03s`, `0` LLM), `step-3` (`5.88s`), `unittest` (`0.07s`) |

### Key Findings
1. **71% remote token reduction on a 3-step plan (`2,210` → `650` tokens), higher on larger repos:** Handing a compact `plan.json` to `./andare exec` and returning a compact `report.json` avoids remote file ingestion, multi-turn edit diffs, and raw test logs—executing in **`9.97s`** on 8 GB Apple Silicon with only **`2` local LLM calls**.
2. **`replace_window` eliminates duplicate-function bugs on small symbols:** When `symbol` spans `<= 60` lines, skipping `pick_anchor` and replacing the exact symbol window (`REPLACE_LINES L166-L170`) cuts both latency (`55.2s` → `9.97s`) and LLM calls (`3` → `2`), while eliminating `INSERT_BEFORE def` duplication.
3. **Test-runner traceback filtering is essential for local repair:** Filtering `/unittest/` and `/importlib/` frames out of `extract_top_errors` ensures real `SyntaxError`/`IndentationError` lines and project file paths stay inside the 5-line repair budget.
