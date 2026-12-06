package com.andare.agent;

import com.andare.agent.DiffParser.ProposedEdit;
import com.andare.lang.ProjectStructure;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.InferenceObserver;
import com.andare.model.ModelClient;
import com.andare.model.ToolCall;
import com.andare.model.ToolDefinition;
import com.andare.tools.EditFileTool;
import com.andare.tools.ReadFileTool;
import com.andare.tools.ReadSymbolTool;
import com.andare.tools.RunBuildTestTool;
import com.andare.tools.Tool;
import com.andare.tools.ToolRegistry;
import com.andare.ui.TerminalPrinter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates the Planner (Ministral) and Coder (Codestral / JetBrains Mellum)
 * models sequentially so they never compete for memory on 8 GB machines.
 */
public final class DualModelOrchestrator {

    private static final int MAX_PLANNER_TOOL_ROUNDS = 4;
    private static final int MAX_REPAIR_ATTEMPTS = 2;
    private static final int MAX_EXCERPT_CHARS = 1800;
    private static final int MAX_CODER_CONTEXT_CHARS = 6500;

    private final ModelClient client;
    private final SessionContext context;
    private final ToolRegistry tools;
    private final EditFileTool editTool;
    private final RunBuildTestTool buildTestTool;
    private final TerminalPrinter printer;

    public DualModelOrchestrator(
            ModelClient client,
            SessionContext context,
            ToolRegistry tools,
            EditFileTool editTool,
            RunBuildTestTool buildTestTool,
            TerminalPrinter printer) {
        this.client = client;
        this.context = context;
        this.tools = tools;
        this.editTool = editTool;
        this.buildTestTool = buildTestTool;
        this.printer = printer;
    }

    private record PlanOutcome(CodingPlan plan, List<String> gatheredToolExcerpts) {}

    public CodingPlan runPlanOnly(String task, String plannerModel, CancellationToken token) throws IOException {
        return runPlanWithFindings(task, plannerModel, token).plan();
    }

    private PlanOutcome runPlanWithFindings(String task, String plannerModel, CancellationToken token)
            throws IOException {
        printer.phaseBanner("PLAN", plannerModel);
        ProjectStructure structure = context.structure();
        String systemPrompt = buildPlannerSystemPrompt(structure);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.of(ChatMessage.Role.SYSTEM, systemPrompt));
        for (ChatMessage turn : context.recentTurns()) {
            messages.add(turn);
        }
        StringBuilder userPrompt = new StringBuilder();
        String pinned = context.formatPinnedBrief(2200);
        if (!pinned.isEmpty()) {
            userPrompt.append("Pinned context:\n").append(pinned).append("\n\n");
        }
        userPrompt.append("Task: ").append(task);
        messages.add(ChatMessage.of(ChatMessage.Role.USER, userPrompt.toString()));

        List<ToolDefinition> readOnlyDefs = tools.definitions(false);
        List<String> gatheredExcerpts = new ArrayList<>();
        InferenceObserver loadObserver = createLoadObserver();
        String finalText = "";

        for (int round = 0; round < MAX_PLANNER_TOOL_ROUNDS; round++) {
            ChatTurnResult res = client.chatWithTools(
                    plannerModel, messages, readOnlyDefs, piece -> {}, loadObserver, token);
            if (!res.hasToolCalls()) {
                finalText = res.content();
                break;
            }
            messages.add(ChatMessage.assistantToolCalls(res.content(), res.toolCalls()));
            for (ToolCall tc : res.toolCalls()) {
                String toolOut = executeReadOnlyTool(tc);
                messages.add(ChatMessage.toolResult("[" + tc.name() + "]\n" + toolOut));
                if (!"project_structure".equals(tc.name())
                        && !toolOut.startsWith("Tool error")
                        && !toolOut.startsWith("Symbol not found")) {
                    String capped = toolOut.length() > MAX_EXCERPT_CHARS
                            ? toolOut.substring(0, MAX_EXCERPT_CHARS) + "\n...(excerpt truncated)"
                            : toolOut;
                    gatheredExcerpts.add(capped);
                }
            }
            if (round == MAX_PLANNER_TOOL_ROUNDS - 1) {
                ChatTurnResult wrapUp = client.chatWithTools(
                        plannerModel, messages, List.of(), piece -> {}, loadObserver, token);
                finalText = wrapUp.content();
            }
        }
        return new PlanOutcome(CodingPlan.parseFromModelReply(task, finalText), gatheredExcerpts);
    }

    public String runCodeTask(
            String task,
            String plannerModel,
            String coderModel,
            boolean sequentialSwap,
            CancellationToken token) throws IOException {
        boolean sameModel = plannerModel.equalsIgnoreCase(coderModel);

        PlanOutcome outcome = runPlanWithFindings(task, plannerModel, token);
        CodingPlan plan = outcome.plan();
        if (!sameModel && sequentialSwap) {
            printer.info("Unloading planner '" + plannerModel + "' to free RAM for coder...");
            try {
                client.unloadModel(plannerModel);
            } catch (IOException ignored) {
                // Best-effort unload before loading coder.
            }
        }

        if (token != null && token.isCancelled()) {
            return "Cancelled.";
        }

        try {
            printer.phaseBanner("CODE", coderModel);
            String groundedFiles = gatherGroundedContext(plan, outcome.gatheredToolExcerpts());
            printer.info("Grounded context: ~" + groundedFiles.length() + " chars passed to coder.");

            List<ChatMessage> coderMessages = new ArrayList<>();
            coderMessages.add(ChatMessage.of(ChatMessage.Role.SYSTEM, buildCoderSystemPrompt()));

            StringBuilder coderUser = new StringBuilder();
            coderUser.append(plan.toCoderBrief()).append("\n\n");
            String pinned = context.formatPinnedBrief(2200);
            if (!pinned.isEmpty()) {
                coderUser.append("Pinned Context / Logs:\n").append(pinned).append("\n\n");
            }
            if (!groundedFiles.isEmpty()) {
                coderUser.append("Current Workspace Source:\n").append(groundedFiles).append("\n\n");
            }
            coderUser.append("Write the exact <<<EDIT / <<<NEW_FILE blocks to complete the task.");
            coderMessages.add(ChatMessage.of(ChatMessage.Role.USER, coderUser.toString()));

            StringBuilder summary = new StringBuilder();
            summary.append("Plan:\n").append(plan.toCoderBrief()).append("\n\n");

            InferenceObserver coderObserver = createLoadObserver();
            for (int attempt = 0; attempt <= MAX_REPAIR_ATTEMPTS; attempt++) {
                if (token != null && token.isCancelled()) {
                    break;
                }
                AtomicBoolean streamed = new AtomicBoolean(false);
                ChatTurnResult coderTurn = client.withReplyBudget(1800)
                        .chatWithTools(
                                coderModel,
                                coderMessages,
                                List.of(),
                                piece -> {
                                    if (!piece.isEmpty()) {
                                        streamed.set(true);
                                        printer.writer().print(piece);
                                        printer.writer().flush();
                                    }
                                },
                                coderObserver,
                                token);
                String coderReply = coderTurn.content();
                if (streamed.get()) {
                    printer.writer().println();
                    printer.writer().flush();
                }
                printMetricsIfPresent("coder", coderTurn.metrics());
                coderMessages.add(ChatMessage.of(ChatMessage.Role.ASSISTANT, coderReply));

                List<ProposedEdit> edits = DiffParser.parse(coderReply);
                if (edits.isEmpty()) {
                    if (!streamed.get()) {
                        summary.append("Coder response:\n").append(coderReply).append('\n');
                    } else {
                        summary.append("No <<<EDIT blocks emitted.\n");
                    }
                    break;
                }

                int appliedCount = 0;
                for (ProposedEdit edit : edits) {
                    try {
                        String outcomeText = editTool.applyDirect(
                                edit.path(), edit.search(), edit.replace(), edit.newFile());
                        printer.info(outcomeText);
                        summary.append("- ").append(outcomeText).append('\n');
                        if (outcomeText.startsWith("Applied edit")) {
                            appliedCount++;
                        }
                    } catch (IOException e) {
                        String err = "Edit failed for " + edit.path() + ": " + e.getMessage();
                        printer.warn(err);
                        summary.append("- ").append(err).append('\n');
                    }
                }

                if (appliedCount == 0) {
                    break;
                }
                context.invalidateStructure();

                String verifyTarget = plan.verifyTarget();
                String verifyOut = buildTestTool.execute(
                        verifyTarget.isBlank()
                                ? Map.of("action", "test")
                                : Map.of("action", "test", "target", verifyTarget));
                printer.println(verifyOut);
                summary.append("\nVerification:\n").append(verifyOut).append('\n');

                if (!verifyOut.startsWith("FAILED")) {
                    break;
                }
                if (attempt < MAX_REPAIR_ATTEMPTS) {
                    printer.warn("Verification failed — asking coder for targeted fix (attempt "
                            + (attempt + 1) + "/" + MAX_REPAIR_ATTEMPTS + ")...");
                    coderMessages.add(ChatMessage.of(
                            ChatMessage.Role.USER,
                            "Build/test verification failed with:\n" + verifyOut
                                    + "\nProvide minimal <<<EDIT blocks to fix the failure."));
                }
            }

            String finalOut = summary.toString().trim();
            context.addTurn(ChatMessage.Role.USER, task);
            context.addTurn(ChatMessage.Role.ASSISTANT, finalOut);
            return finalOut;
        } finally {
            if (sequentialSwap && !sameModel) {
                try {
                    client.unloadModel(coderModel);
                } catch (IOException ignored) {
                    // Best-effort unload after coding turn.
                }
            }
        }
    }

    private InferenceObserver createLoadObserver() {
        return new InferenceObserver() {
            private boolean announcedColdLoad = false;

            @Override
            public void onProcessingPrompt(boolean warmInMemory) {
                if (!warmInMemory) {
                    announcedColdLoad = true;
                    printer.info("  (loading model into RAM...)");
                }
            }

            @Override
            public void onModelLoaded() {
                if (announcedColdLoad) {
                    printer.info("  (model loaded, processing prompt...)");
                }
            }
        };
    }

    private void printMetricsIfPresent(String label, ChatMetrics metrics) {
        if (metrics != null && metrics.hasData()) {
            printer.info(String.format(
                    Locale.ROOT,
                    "[%s: prompt %d tok -> wrote %d tok @ %.1f tok/s]",
                    label,
                    metrics.promptTokens(),
                    metrics.outputTokens(),
                    metrics.outputTokensPerSecond()));
        }
    }

    private String executeReadOnlyTool(ToolCall tc) {
        Optional<Tool> maybe = tools.find(tc.name());
        if (maybe.isEmpty()) {
            return "Unknown tool: " + tc.name();
        }
        Tool tool = maybe.get();
        if (tool.isWriteOrExec()) {
            return "Blocked: Planner may only invoke read-only inspection tools.";
        }
        try {
            printer.info("  -> " + tool.describeAction(tc.arguments()));
            return tool.execute(tc.arguments());
        } catch (IOException e) {
            return "Tool error (" + tc.name() + "): " + e.getMessage();
        }
    }

    private String gatherGroundedContext(CodingPlan plan, List<String> plannerExcerpts) {
        StringBuilder sb = new StringBuilder();
        Set<String> seenFiles = new LinkedHashSet<>();

        Optional<Tool> readFile = tools.find("read_file");
        if (readFile.isPresent() && readFile.get() instanceof ReadFileTool rf) {
            for (String path : plan.targetFiles()) {
                if (seenFiles.size() >= 4 || sb.length() >= MAX_CODER_CONTEXT_CHARS) {
                    break;
                }
                if (!seenFiles.add(path)) {
                    continue;
                }
                try {
                    sb.append(rf.execute(Map.of("path", path, "start_line", "1", "end_line", "140")))
                            .append("\n---\n");
                } catch (IOException ignored) {
                    // File may not exist yet (new file to create).
                }
            }
        }

        Optional<Tool> readSym = tools.find("read_symbol");
        if (readSym.isPresent() && readSym.get() instanceof ReadSymbolTool rs) {
            for (String sym : plan.relevantSymbols()) {
                if (sb.length() >= MAX_CODER_CONTEXT_CHARS) {
                    break;
                }
                try {
                    String out = rs.execute(Map.of("symbol", sym));
                    if (!out.startsWith("Symbol not found")) {
                        String header = out.split("\n", 2)[0];
                        if (sb.indexOf(header) < 0) {
                            sb.append(out).append("\n---\n");
                        }
                    }
                } catch (IOException ignored) {
                    // Ignore missing symbols.
                }
            }
        }

        if (plannerExcerpts != null) {
            for (String excerpt : plannerExcerpts) {
                if (sb.length() >= MAX_CODER_CONTEXT_CHARS) {
                    break;
                }
                String firstLine = excerpt.split("\n", 2)[0].trim();
                if (!firstLine.isEmpty() && sb.indexOf(firstLine) >= 0) {
                    continue;
                }
                int remaining = MAX_CODER_CONTEXT_CHARS - sb.length();
                if (remaining < 200) {
                    break;
                }
                if (excerpt.length() > remaining) {
                    sb.append(excerpt, 0, remaining).append("\n...(truncated)\n---\n");
                } else {
                    sb.append(excerpt).append("\n---\n");
                }
            }
        }
        return sb.toString().trim();
    }

    private static String buildPlannerSystemPrompt(ProjectStructure structure) {
        return """
                You are Andare's local Java Planner. Your job is to inspect the project structure,
                relevant classes/methods, and any log issues using read-only tools, then output a
                concise coding plan for the Coder model.
                Do NOT write full code implementations. End with a crisp plan in this format:
                Files: <comma-separated relative file paths>
                Symbols: <comma-separated Class or Class#method names>
                Steps:
                1. <concrete change>
                2. <concrete change>
                Verify: <specific test class or leave blank for full suite>

                Current project summary:
                """ + structure.toCompactSummary(1800);
    }

    private static String buildCoderSystemPrompt() {
        return """
                You are Andare's local Java Coder. Produce clean, idiomatic Java 21 code changes.
                Output changes using ONLY these exact block delimiters so Andare can preview unified diffs:

                <<<EDIT relative/path/ToFile.java
                <<<SEARCH
                exact existing lines to replace
                ===
                replacement lines
                >>>REPLACE
                >>>END

                Or for brand-new files:
                <<<NEW_FILE relative/path/ToNewFile.java
                full file contents
                >>>END

                Rules:
                - Always use real workspace paths under src/main/java/ or src/test/java/ shown in Current Workspace Source.
                - Never use placeholder comments like "// Replace with actual..." or invent stub classes.
                - Quote exact existing lines inside <<<SEARCH.
                - Keep edits minimal, well-documented, and preserve unrelated code.
                """;
    }
}
