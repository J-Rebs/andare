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

### Key Findings
1. **`Ministral-3-3B` solo is currently the strongest 8 GB setup in v2 (`28.5s`, 1st-shot pass):** Once v2 removed JSON string code escaping and split editing into `pick_anchor` + raw fenced code, `Ministral-3-3B` handled *both* enum routing and Java code generation better than dedicated `Qwen2.5-Coder-3B` handled routing—with zero model swaps.
2. **Routing accuracy dominates total reliability:** All 4 single-model failures (`Qwen`, `Phi-4-Mini`, `LFM2-2.6B`, `LFM3-1.7B`) failed during `locate` before code quality even mattered (`pick-dir` or `pick-chunk` missed `ChatCli.java L901-L1100`).
3. **Thinking-capable models need explicit `"think": false`:** `LFM3-1.7B` runs fast (`41–55 tok/s`) but burns short `max_tokens` budgets inside Ollama's `message.thinking` field unless `"think": false` is sent in `/api/chat`.

### Next Experiments Queue
- **`gemma4:e4b`** (~2.5 GB, PLE ~4B effective params, native agentic/structured support) solo for locator + coder.
- **`gemma4:e2b`** (~1.5 GB, PLE ~2.3B effective params) solo for locator + coder speed comparison.
- **`gemma3:4b`** as dense 4B baseline on 8 GB RAM.
- **`LFM3-1.7B`** re-test after adding an optional `"think": false` flag in `src/andare/ollama.py`.
