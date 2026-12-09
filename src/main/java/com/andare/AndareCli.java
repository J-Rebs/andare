package com.andare;

import com.andare.agent.AgentMode;
import com.andare.agent.CodingPlan;
import com.andare.agent.DualModelOrchestrator;
import com.andare.agent.RepoMapper;
import com.andare.agent.SessionContext;
import com.andare.helper.CodeExplainer;
import com.andare.lang.LanguagePack;
import com.andare.lang.LanguageRegistry;
import com.andare.lang.ProjectStructure;
import com.andare.model.CancellationToken;
import com.andare.model.ModelClient;
import com.andare.model.profile.HardwareProfile;
import com.andare.model.profile.ModelPreset;
import com.andare.runtime.LocalRuntime;
import com.andare.tools.AnalyzeLogTool;
import com.andare.tools.ApprovalPrompt;
import com.andare.tools.AskUserTool;
import com.andare.tools.EditFileTool;
import com.andare.tools.ListFilesTool;
import com.andare.tools.ProjectStructureTool;
import com.andare.tools.ReadFileTool;
import com.andare.tools.ReadSymbolTool;
import com.andare.tools.RunBuildTestTool;
import com.andare.tools.RunCommandTool;
import com.andare.tools.SearchCodeTool;
import com.andare.tools.ToolRegistry;
import com.andare.tools.UndoHistory;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Interactive REPL and one-shot runner for Andare.
 */
public final class AndareCli {

    private final CliConfig config;
    private final HardwareProfile hardware;
    private final ModelClient client;
    private final LocalRuntime runtime;
    private final LanguageRegistry languageRegistry;
    private final BufferedReader in;
    private final TerminalPrinter printer;

    private AgentMode activeMode;
    private String plannerModel;
    private String coderModel;

    public AndareCli(
            CliConfig config,
            HardwareProfile hardware,
            ModelClient client,
            LocalRuntime runtime,
            LanguageRegistry languageRegistry,
            BufferedReader in,
            PrintWriter out) {
        this.config = config;
        this.hardware = hardware;
        this.client = client;
        this.runtime = runtime;
        this.languageRegistry = languageRegistry;
        this.in = in;
        this.printer = new TerminalPrinter(out, config.color());
        this.activeMode = config.mode();
        this.plannerModel = config.plannerModel();
        this.coderModel = config.coderModel();
    }

    public int run(String pipedStdin) throws IOException {
        if (config.showHelp()) {
            printer.println(CliConfig.helpText());
            return 0;
        }
        if (config.showVersion()) {
            printer.println("Andare CLI " + CliConfig.VERSION);
            return 0;
        }
        if (!Files.isDirectory(config.projectDir())) {
            printer.error("Project directory does not exist: " + config.projectDir());
            return 1;
        }

        LanguagePack languagePack = resolveLanguagePack();
        WorkspaceGuard guard = new WorkspaceGuard(config.projectDir());
        UndoHistory undoHistory = new UndoHistory();
        SessionContext context = new SessionContext(guard, languagePack, undoHistory);

        ApprovalPrompt prompt = (title, details, warning) -> askApproval(title, details, warning);
        EditFileTool editTool = new EditFileTool(guard, undoHistory, prompt, config.color());
        RunBuildTestTool buildTestTool = new RunBuildTestTool(guard, languagePack, prompt);
        AnalyzeLogTool analyzeLogTool = new AnalyzeLogTool(guard, languagePack);
        ReadFileTool readFileTool = new ReadFileTool(guard);
        ReadSymbolTool readSymbolTool = new ReadSymbolTool(guard, languagePack);
        ProjectStructureTool structureTool = new ProjectStructureTool(guard, languagePack);
        SearchCodeTool searchCodeTool = new SearchCodeTool(guard);
        ListFilesTool listFilesTool = new ListFilesTool(guard);
        AskUserTool askUserTool = new AskUserTool((question, options) -> askUserQuestion(question, options));
        RunCommandTool runCommandTool = new RunCommandTool(guard, prompt);

        ToolRegistry registry = new ToolRegistry();
        registry.register(structureTool);
        registry.register(listFilesTool);
        registry.register(readSymbolTool);
        registry.register(readFileTool);
        registry.register(searchCodeTool);
        registry.register(analyzeLogTool);
        registry.register(askUserTool);
        registry.register(editTool);
        registry.register(buildTestTool);
        registry.register(runCommandTool);

        // 1. Offline structure or AST map inspection (--structure / --map, 0 LLM tokens)
        RepoMapper repoMapper = new RepoMapper();
        if (config.structureOnly()) {
            ProjectStructure structure = context.structure();
            printer.println(structure.toCompactSummary(12000));
            return 0;
        }
        if (config.mapOnly()) {
            String map = repoMapper.buildAndCache(guard, languagePack, printer, 6000);
            printer.println(map);
            return 0;
        }

        // 2. Pin log if --log was supplied; standalone --log exits offline cleanly
        if (!config.logPath().isBlank()) {
            String logReport = analyzeLogTool.execute(Map.of("path", config.logPath()));
            if (config.taskPrompt().isBlank() && config.explainTarget().isBlank()) {
                printer.println(logReport);
                return 0;
            }
            context.pin("Log analysis (" + config.logPath() + ")", logReport);
        }

        // 3. Model-backed paths: ensure local server & models are ready
        DualModelOrchestrator orchestrator = new DualModelOrchestrator(
                client, context, registry, editTool, buildTestTool, printer, repoMapper);
        CodeExplainer explainer = new CodeExplainer(client, context, registry, printer);

        try {
            if (!config.explainTarget().isBlank()) {
                if (!ensureRuntimeAndModel(plannerModel)) {
                    return 1;
                }
                explainer.explain(config.explainTarget(), plannerModel, CancellationToken.none());
                return 0;
            }

            if (!config.taskPrompt().isBlank() || (pipedStdin != null && !pipedStdin.isBlank())) {
                String fullTask = buildOneShotTask(config.taskPrompt(), pipedStdin);
                if (!ensureRuntimeAndModel(plannerModel)) {
                    return 1;
                }
                if (activeMode == AgentMode.HELPER) {
                    explainer.explain(fullTask, plannerModel, CancellationToken.none());
                } else if (activeMode == AgentMode.PLAN) {
                    CodingPlan plan = orchestrator.runPlanOnly(fullTask, plannerModel, CancellationToken.none());
                    printer.println(plan.toCoderBrief());
                } else {
                    if (!coderModel.equals(plannerModel) && !ensureRuntimeAndModel(coderModel)) {
                        return 1;
                    }
                    String out = orchestrator.runCodeTask(
                            fullTask,
                            plannerModel,
                            coderModel,
                            shouldSequentialSwap(),
                            CancellationToken.none());
                    printer.println(out);
                }
                return 0;
            }

            // 4. Interactive REPL
            printBanner(context);
            return runRepl(context, orchestrator, explainer, repoMapper, structureTool, readSymbolTool, readFileTool, analyzeLogTool, buildTestTool);
        } finally {
            unloadQuietly(plannerModel);
            if (!coderModel.equals(plannerModel)) {
                unloadQuietly(coderModel);
            }
            runtime.close();
        }
    }

    private int runRepl(
            SessionContext context,
            DualModelOrchestrator orchestrator,
            CodeExplainer explainer,
            RepoMapper repoMapper,
            ProjectStructureTool structureTool,
            ReadSymbolTool readSymbolTool,
            ReadFileTool readFileTool,
            AnalyzeLogTool analyzeLogTool,
            RunBuildTestTool buildTestTool) throws IOException {
        boolean runtimeChecked = false;
        while (true) {
            printer.writer().print("andare [" + activeMode.flagName() + "] > ");
            printer.writer().flush();
            String line = in.readLine();
            if (line == null) {
                return 0;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }

            if (trimmed.startsWith("/")) {
                String[] parts = trimmed.split("\\s+", 2);
                String cmd = parts[0].toLowerCase();
                String arg = parts.length > 1 ? parts[1].trim() : "";

                switch (cmd) {
                    case "/exit", "/quit" -> {
                        printer.info("Shutting down Andare.");
                        return 0;
                    }
                    case "/help" -> printReplHelp();
                    case "/mode" -> handleModeCommand(arg);
                    case "/helper" -> handleHelperToggle(arg);
                    case "/structure" -> printer.println(structureTool.execute(Map.of()));
                    case "/map" -> {
                        String map = repoMapper.buildAndCache(
                                context.guard(), context.languagePack(), printer, 6000);
                        printer.println(map);
                    }
                    case "/symbol" -> {
                        if (arg.isEmpty()) {
                            printer.warn("Usage: /symbol <ClassName or ClassName#method>");
                        } else {
                            String out = readSymbolTool.execute(Map.of("symbol", arg));
                            context.setLastFocusedTarget(arg);
                            context.pin("Symbol " + arg, out);
                            printer.println(out);
                        }
                    }
                    case "/file" -> handleFileCommand(arg, readFileTool, context);
                    case "/log" -> handleLogCommand(arg, analyzeLogTool, context);
                    case "/test" -> {
                        String out = buildTestTool.execute(
                                arg.isEmpty() ? Map.of("action", "test") : Map.of("action", "test", "target", arg));
                        printer.println(out);
                    }
                    case "/undo" -> {
                        Optional<String> undone = context.undoHistory().undoLast(context.guard());
                        if (undone.isPresent()) {
                            context.invalidateStructure();
                            printer.success(undone.get());
                        } else {
                            printer.info("Nothing to undo.");
                        }
                    }
                    case "/planner" -> {
                        if (arg.isEmpty()) {
                            printer.info("Planner model: " + plannerModel);
                        } else {
                            plannerModel = arg;
                            printer.success("Planner model switched to: " + plannerModel);
                        }
                    }
                    case "/coder" -> handleCoderSwitch(arg);
                    case "/use", "/model" -> handleUseBothSwitch(arg);
                    case "/models" -> printModels();
                    case "/status" -> printStatus(context);
                    case "/clear" -> {
                        context.clearHistory();
                        printer.info("Cleared conversation history and pinned context.");
                    }
                    case "/explain", "/overview" -> {
                        if (!runtimeChecked) {
                            if (!ensureRuntimeAndModel(plannerModel)) {
                                break;
                            }
                            runtimeChecked = true;
                        }
                        String target = "/overview".equals(cmd) && arg.isEmpty() ? "repo" : arg;
                        explainer.explain(target, plannerModel, CancellationToken.none());
                    }
                    case "/plan" -> {
                        if (arg.isEmpty()) {
                            printer.warn("Usage: /plan <task description>");
                            break;
                        }
                        if (!ensureRuntimeAndModel(plannerModel)) {
                            break;
                        }
                        runtimeChecked = true;
                        CodingPlan plan = orchestrator.runPlanOnly(arg, plannerModel, CancellationToken.none());
                        printer.println(plan.toCoderBrief());
                    }
                    case "/code" -> {
                        if (arg.isEmpty()) {
                            printer.warn("Usage: /code <task description>");
                            break;
                        }
                        if (!ensureRuntimeAndModel(plannerModel)
                                || (!coderModel.equals(plannerModel) && !ensureRuntimeAndModel(coderModel))) {
                            break;
                        }
                        runtimeChecked = true;
                        String out = orchestrator.runCodeTask(
                                arg, plannerModel, coderModel, shouldSequentialSwap(), CancellationToken.none());
                        printer.println(out);
                    }
                    default -> printer.warn("Unknown command: " + cmd + " (type /help)");
                }
                continue;
            }

            // Natural language prompt routed by activeMode
            if (activeMode == AgentMode.HELPER) {
                if (!ensureRuntimeAndModel(plannerModel)) {
                    continue;
                }
                explainer.explain(trimmed, plannerModel, CancellationToken.none());
            } else if (activeMode == AgentMode.PLAN) {
                if (!ensureRuntimeAndModel(plannerModel)) {
                    continue;
                }
                CodingPlan plan = orchestrator.runPlanOnly(trimmed, plannerModel, CancellationToken.none());
                printer.println(plan.toCoderBrief());
            } else {
                if (!ensureRuntimeAndModel(plannerModel)
                        || (!coderModel.equals(plannerModel) && !ensureRuntimeAndModel(coderModel))) {
                    continue;
                }
                String out = orchestrator.runCodeTask(
                        trimmed, plannerModel, coderModel, shouldSequentialSwap(), CancellationToken.none());
                printer.println(out);
            }
        }
    }

    private void handleModeCommand(String arg) {
        if (arg.isEmpty()) {
            printer.info("Active mode: " + activeMode.flagName() + " — " + activeMode.summary());
            return;
        }
        try {
            activeMode = AgentMode.fromString(arg);
            printer.success("Switched mode to: " + activeMode.flagName() + " (" + activeMode.summary() + ")");
        } catch (IllegalArgumentException e) {
            printer.warn(e.getMessage());
        }
    }

    private void handleHelperToggle(String arg) {
        if ("off".equalsIgnoreCase(arg)) {
            activeMode = AgentMode.CODE;
            printer.success("Helper mode OFF (back to code mode).");
        } else {
            activeMode = AgentMode.HELPER;
            printer.success("Helper mode ON — ask about any class, method, or file, or run /explain <target>.");
        }
    }

    private void handleFileCommand(String arg, ReadFileTool readFileTool, SessionContext context) throws IOException {
        if (arg.isEmpty()) {
            printer.warn("Usage: /file <path> [start-end]");
            return;
        }
        String[] parts = arg.split("\\s+");
        Map<String, String> params = new HashMap<>();
        params.put("path", parts[0]);
        if (parts.length > 1) {
            String range = parts[1];
            int dash = range.indexOf('-');
            if (dash > 0) {
                params.put("start_line", range.substring(0, dash));
                params.put("end_line", range.substring(dash + 1));
            } else {
                params.put("start_line", range);
            }
        }
        String out = readFileTool.execute(params);
        context.setLastFocusedTarget(parts[0]);
        context.pin("File " + parts[0], out);
        printer.println(out);
    }

    private void handleLogCommand(String arg, AnalyzeLogTool analyzeLogTool, SessionContext context) throws IOException {
        if (arg.isEmpty()) {
            printer.warn("Usage: /log <path> [ERROR|WARN]");
            return;
        }
        String[] parts = arg.split("\\s+");
        Map<String, String> params = new HashMap<>();
        params.put("path", parts[0]);
        if (parts.length > 1) {
            params.put("severity", parts[1]);
        }
        String out = analyzeLogTool.execute(params);
        context.pin("Log " + parts[0], out);
        printer.println(out);
    }

    private void handleCoderSwitch(String arg) {
        if (arg.isEmpty()) {
            printer.info("Coder model: " + coderModel);
            return;
        }
        Optional<ModelPreset> preset = ModelPreset.fromId(arg);
        if (preset.isPresent()) {
            ModelPreset p = preset.get();
            coderModel = p.modelId();
            printer.success("Coder switched to preset '" + p.presetId() + "': " + coderModel);
            String advisory = p.memoryAdvisory(hardware);
            if (!advisory.isEmpty()) {
                printer.warn(advisory);
            }
        } else {
            coderModel = arg;
            printer.success("Coder switched to custom local model: " + coderModel);
        }
    }

    private void printModels() {
        printer.header("Curated Local Presets (zero API keys):");
        for (ModelPreset p : ModelPreset.values()) {
            printer.println(String.format(
                    "  %-16s (~%.2f GiB) -> %s", p.presetId(), p.approxSizeGiB(), p.description()));
        }
        if (client.isServerReachable()) {
            try {
                List<String> installed = client.listModels();
                printer.header("\nInstalled on local " + client.providerName() + " (" + client.endpoint() + "):");
                if (installed.isEmpty()) {
                    printer.info("  (none yet — models pull automatically on first use)");
                } else {
                    for (String m : installed) {
                        printer.println("  - " + m);
                    }
                }
            } catch (IOException e) {
                printer.warn("Could not list installed models: " + e.getMessage());
            }
        }
    }

    private void printStatus(SessionContext context) {
        printer.header("Andare Status");
        printer.println("  Project:  " + config.projectDir());
        printer.println("  Language: " + context.languagePack().displayName());
        printer.println("  Mode:     " + activeMode.flagName());
        printer.println("  Planner:  " + plannerModel + " [" + client.tuningDescription(plannerModel) + "]");
        printer.println("  Coder:    " + coderModel + " [" + client.tuningDescription(coderModel) + "]");
        printer.println("  Swap:     " + (shouldSequentialSwap() ? "Sequential unload/load (RAM-safe)" : "Shared"));
        printer.println("  Undo:     " + context.undoHistory().size() + " edit(s) available");
    }

    private void printBanner(SessionContext context) {
        printer.header("Andare " + CliConfig.VERSION + " — Local Java Coding Companion & Mentor");
        printer.info("Project:  " + config.projectDir() + " (" + context.languagePack().displayName() + ")");
        printer.info(String.format("Hardware: %.1f GiB RAM%s | Sequential swap: %s",
                hardware.totalMemoryGiB(),
                hardware.appleSilicon() ? " (Apple Silicon)" : "",
                shouldSequentialSwap() ? "ON" : "OFF"));
        printer.info("Planner:  " + plannerModel);
        printer.info("Coder:    " + coderModel);
        printer.info("Mode:     " + activeMode.flagName() + " | Type /help for commands, /helper for mentor mode.");
    }

    private void printReplHelp() {
        printer.println("""
                Commands:
                  /structure                  Show project build system, packages, classes & test pairings
                  /map                        Show deterministic ultra-dense AST repo map (0 LLM tokens, < 50 ms)
                  /symbol <Class[#method]>    Inspect and pin a class or method with line numbers
                  /file <path> [start-end]    Inspect and pin a file slice
                  /log <path> [ERROR|WARN]    Analyze a log/stack trace and pin resolved source frames
                  /explain [target|repo]      Helper Mode: explain a class/method or the whole AST repo map
                  /overview                   Explain repo architecture & Class#method anchors for better /code prompts
                  /helper [on|off]            Toggle Helper / Mentor Mode
                  /plan <task>                Run Planner only without editing files
                  /code <task>                Run Planner -> Coder -> [y/N] diff edits -> [y/N] tests
                  /mode [code|plan|helper]    Switch active mode
                  /test [TestClass]           Run project build/tests ([y/N] approval)
                  /undo                       Revert the last applied file edit
                  /use <preset|model>         Switch BOTH Planner & Coder (e.g. '/use liquid-fast', '/use liquid-big', '/use qwen', '/use ministral')
                  /planner <model>            Switch local Planner model
                  /coder <preset|model>       Switch local Coder (liquid-fast, liquid-big, liquid-8b, qwen, qwen-7b, ministral, codestral-local, mellum)
                  /models                     List curated presets and installed local models
                  /status                     Show active models, tuning, and undo stack
                  /clear                      Clear session history and pinned context
                  /exit                       Unload models and quit
                """);
    }

    private boolean ensureRuntimeAndModel(String modelName) {
        if (!client.isServerReachable()) {
            if (!config.autoStartRuntime() || !runtime.ensureRunning(client, printer.writer())) {
                printer.error("Cannot reach local model server at " + client.endpoint() + ". "
                        + client.connectionHint());
                return false;
            }
        }
        try {
            if (client.isModelAvailable(modelName)) {
                return true;
            }
            if (!client.supportsPull()) {
                printer.error("Model '" + modelName + "' is not loaded on " + client.endpoint() + ".");
                return false;
            }
            printer.info("Pulling local model '" + modelName + "' (one-time download)...");
            final int[] lastBucket = {-1};
            client.pullModel(modelName, progress -> {
                int pct = progress.percent();
                if (pct >= 0) {
                    int bucket = pct / 10;
                    if (bucket != lastBucket[0]) {
                        lastBucket[0] = bucket;
                        printer.info("  " + progress.status() + ": " + pct + "%");
                    }
                }
            });
            printer.success("Model ready: " + modelName);
            return true;
        } catch (IOException e) {
            printer.error("Failed preparing model '" + modelName + "': " + e.getMessage());
            return false;
        }
    }

    private String askUserQuestion(String question, String options) throws IOException {
        printer.header("\n[?] Andare asks: " + question);
        if (options != null && !options.isBlank()) {
            printer.info("    Options: " + options);
        }
        printer.writer().print("you > ");
        printer.writer().flush();
        String answer = in.readLine();
        return answer == null ? "" : answer.trim();
    }

    private boolean askApproval(String title, String details, String safetyWarning) {
        printer.header("\n" + title);
        if (safetyWarning != null && !safetyWarning.isBlank()) {
            printer.warn(safetyWarning);
        }
        if (details != null && !details.isBlank()) {
            printer.println(details);
        }
        printer.writer().print("Allow? [y/N] ");
        printer.writer().flush();
        try {
            String answer = in.readLine();
            if (answer == null) {
                return false;
            }
            String norm = answer.trim().toLowerCase();
            return "y".equals(norm) || "yes".equals(norm);
        } catch (IOException e) {
            return false;
        }
    }

    private LanguagePack resolveLanguagePack() {
        if (!config.languageId().isBlank()) {
            return languageRegistry.findById(config.languageId())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Unknown language pack '" + config.languageId() + "'"));
        }
        return languageRegistry.detectForWorkspace(config.projectDir())
                .orElseGet(() -> languageRegistry.findById("java").orElseThrow());
    }

    private boolean shouldSequentialSwap() {
        return !plannerModel.equalsIgnoreCase(coderModel);
    }

    private void handleUseBothSwitch(String arg) {
        if (arg.isEmpty()) {
            printer.info("Active Planner & Coder: " + plannerModel + " / " + coderModel);
            return;
        }
        Optional<ModelPreset> preset = ModelPreset.fromId(arg);
        if (preset.isPresent()) {
            ModelPreset p = preset.get();
            plannerModel = p.modelId();
            coderModel = p.modelId();
            printer.success("Planner & Coder switched to '" + p.presetId() + "': " + coderModel + " (0s swap)");
            String advisory = p.memoryAdvisory(hardware);
            if (!advisory.isEmpty()) {
                printer.warn(advisory);
            }
        } else {
            plannerModel = arg;
            coderModel = arg;
            printer.success("Planner & Coder switched to: " + arg + " (0s swap)");
        }
    }

    private void unloadQuietly(String modelName) {
        try {
            client.unloadModel(modelName);
        } catch (IOException ignored) {
            // Best-effort cleanup on shutdown.
        }
    }

    private static String buildOneShotTask(String task, String pipedStdin) {
        if (pipedStdin == null || pipedStdin.isBlank()) {
            return task;
        }
        if (task == null || task.isBlank()) {
            return "Analyze and handle this piped input:\n\n" + pipedStdin.trim();
        }
        return task + "\n\nPiped input:\n" + pipedStdin.trim();
    }
}
