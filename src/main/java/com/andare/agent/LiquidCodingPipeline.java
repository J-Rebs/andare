package com.andare.agent;

import com.andare.lang.LogIssue;
import com.andare.lang.java.JavaAstRepoMapper;
import com.andare.lang.java.JavaAstRepoMapper.FileOutline;
import com.andare.lang.java.JavaAstRepoMapper.MemberSpan;
import com.andare.lang.java.JavaAstRepoMapper.ParseCheckResult;
import com.andare.lang.java.JavaAstRepoMapper.RankedFile;
import com.andare.lang.java.JavaAstRepoMapper.TypeOutline;
import com.andare.lang.java.JavaAstSplicer;
import com.andare.lang.java.JavaAstSplicer.Operation;
import com.andare.lang.java.JavaAstSplicer.SpliceRequest;
import com.andare.lang.java.JavaAstSplicer.SpliceResult;
import com.andare.lang.java.JavaLanguagePack;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.InferenceObserver;
import com.andare.model.ModelClient;
import com.andare.tools.AskUserTool;
import com.andare.tools.EditFileTool;
import com.andare.tools.RunBuildTestTool;
import com.andare.tools.Tool;
import com.andare.tools.ToolRegistry;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 4-Stage Ultra-Low-Latency Coding Pipeline tailored for {@code LFM3-1.7B} on
 * 8 GB Apple Silicon Macs:
 * <ol>
 *   <li><b>Stage 1 (0 LLM tokens):</b> Deterministic {@code JavacTask} AST Repo Map
 *       + Okapi BM25 top-9 class context slicing (~300–450 tokens).</li>
 *   <li><b>Stage 2 (Grammar-constrained JSON, ~120–180 tok, {@code think: false}):</b>
 *       Constrained file &amp; anchor symbol routing turn.</li>
 *   <li><b>Stage 3 (Grammar-constrained JSON + deterministic AST {@code SourcePositions} splicing):</b>
 *       Per-file splice without verbatim {@code SEARCH} reproduction, checked in-memory
 *       via {@code JavacTask.parse()} before {@code [y/N]} unified diff preview.</li>
 *   <li><b>Stage 4 (Build/Test verification &amp; targeted AST symbol repair):</b>
 *       Runs {@code mvn test} / {@code gradle test} and feeds any compiler/test error
 *       back to repair the exact enclosing AST symbol.</li>
 * </ol>
 */
public final class LiquidCodingPipeline {

    public static final int BM25_TOP_K = 9;
    public static final int BM25_MAX_CHARS = 3200;
    public static final int BM25_MAX_CHARS_PER_FILE = 600;
    public static final int ROUTING_MAX_TOKENS = 260;
    public static final int EDIT_METHOD_MAX_TOKENS = 768;
    public static final int NEW_FILE_MAX_TOKENS = 896;
    private static final int MAX_BUILD_REPAIR_ROUNDS = 2;
    private static final DateTimeFormatter TRACE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    public record PlannedFileStep(String filePath, String anchorSymbol, String changeSummary) {}

    private final ModelClient client;
    private final SessionContext context;
    private final JavaLanguagePack javaPack;
    private final ToolRegistry tools;
    private final EditFileTool editTool;
    private final RunBuildTestTool buildTestTool;
    private final TerminalPrinter printer;
    private final JavaAstSplicer splicer = new JavaAstSplicer();
    private final Path tracesDir;

    public LiquidCodingPipeline(
            ModelClient client,
            SessionContext context,
            JavaLanguagePack javaPack,
            ToolRegistry tools,
            EditFileTool editTool,
            RunBuildTestTool buildTestTool,
            TerminalPrinter printer) {
        this(client, context, javaPack, tools, editTool, buildTestTool, printer, defaultTracesDir());
    }

    public LiquidCodingPipeline(
            ModelClient client,
            SessionContext context,
            JavaLanguagePack javaPack,
            ToolRegistry tools,
            EditFileTool editTool,
            RunBuildTestTool buildTestTool,
            TerminalPrinter printer,
            Path tracesDir) {
        this.client = client;
        this.context = context;
        this.javaPack = javaPack;
        this.tools = tools;
        this.editTool = editTool;
        this.buildTestTool = buildTestTool;
        this.printer = printer;
        this.tracesDir = tracesDir;
    }

    public static Path defaultTracesDir() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".andare", "traces");
    }

    public List<PlannedFileStep> routeOnly(String task, String modelName, CancellationToken token)
            throws IOException {
        JavaAstRepoMapper mapper = javaPack.astRepoMapper();
        long t0 = System.nanoTime();
        List<RankedFile> sliceFiles = mapper.selectTopRelevantFiles(context.guard().root(), task, BM25_TOP_K);
        String bm25Slice = formatSlice(sliceFiles, BM25_MAX_CHARS);
        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        printer.info("Stage 1 [AST+BM25]: selected top " + sliceFiles.size()
                + " class(es) (~" + Math.max(1, bm25Slice.length() / 4) + " tok) in " + ms + " ms.");

        return runStage2Routing(task, bm25Slice, modelName, new StringBuilder(), token);
    }

    public String execute(String task, String modelName, CancellationToken token) throws IOException {
        return execute(task, modelName, modelName, false, token);
    }

    public String execute(
            String task,
            String routingModel,
            String codingModel,
            boolean sequentialSwap,
            CancellationToken token) throws IOException {
        WorkspaceGuard guard = context.guard();
        JavaAstRepoMapper mapper = javaPack.astRepoMapper();

        StringBuilder trace = new StringBuilder();
        trace.append("# Andare 4-Stage Pipeline Trace\n")
                .append("- Project: `").append(guard.root()).append("`\n")
                .append("- Routing model: `").append(routingModel).append("`\n")
                .append("- Coding model: `").append(codingModel).append("`\n")
                .append("- Task: ").append(task).append("\n\n");

        // Stage 1: Deterministic AST Repo Map + BM25 Top-K Slicing (0 LLM tokens)
        long t0 = System.nanoTime();
        List<RankedFile> sliceFiles = mapper.selectTopRelevantFiles(guard.root(), task, BM25_TOP_K);
        String bm25Slice = formatSlice(sliceFiles, BM25_MAX_CHARS);
        long stage1Ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        printer.info("Stage 1 [AST+BM25]: top " + sliceFiles.size()
                + " class(es) (~" + Math.max(1, bm25Slice.length() / 4) + " tok) in " + stage1Ms + " ms.");
        trace.append("## Stage 1: AST + BM25 Slice (").append(stage1Ms).append(" ms)\n```text\n")
                .append(bm25Slice).append("\n```\n\n");

        // Stage 2: Constrained File & Anchor Routing Turn (JSON Schema, max 180 tok, think=false)
        List<PlannedFileStep> steps = runStage2Routing(task, bm25Slice, routingModel, trace, token);
        if (sequentialSwap && !routingModel.equalsIgnoreCase(codingModel)) {
            try {
                client.unloadModel(routingModel);
            } catch (IOException ignored) {
                // Best-effort unload before loading coder.
            }
        }
        if (steps.isEmpty()) {
            writeTraceQuietly(guard.root(), trace);
            return "No target files routed for task.";
        }

        StringBuilder summary = new StringBuilder();
        summary.append("Routed Plan (").append(steps.size()).append(" step(s)):\n");
        for (int i = 0; i < steps.size(); i++) {
            PlannedFileStep s = steps.get(i);
            summary.append("  ").append(i + 1).append(". ").append(s.filePath())
                    .append(" [").append(s.anchorSymbol()).append("] — ").append(s.changeSummary()).append('\n');
        }
        printer.println(summary.toString().trim());

        // Stage 3: Per-File AST SourcePositions Splicing + In-Memory AST/javac Gate
        int appliedCount = 0;
        Set<String> modifiedRelPaths = new LinkedHashSet<>();
        StringBuilder priorStepSignatures = new StringBuilder();
        for (PlannedFileStep step : steps) {
            if (token != null && token.isCancelled()) {
                writeTraceQuietly(guard.root(), trace);
                return "Cancelled.";
            }
            String effectiveSlice = priorStepSignatures.isEmpty()
                    ? bm25Slice
                    : "Updated/Created Earlier in This Task:\n" + priorStepSignatures + "\n" + bm25Slice;
            String stepOutcome = executeStage3FileStep(task, step, effectiveSlice, codingModel, "", trace, token);
            printer.info(stepOutcome);
            summary.append("- ").append(stepOutcome).append('\n');
            if (stepOutcome.startsWith("Applied edit")) {
                appliedCount++;
                Path resolved = resolveStepPath(guard, step.filePath());
                modifiedRelPaths.add(guard.relativize(resolved).replace('\\', '/'));
                appendUpdatedFileSignature(guard, step.filePath(), priorStepSignatures);
            }
        }

        if (appliedCount == 0) {
            Path traceFile = writeTraceQuietly(guard.root(), trace);
            if (traceFile != null) {
                printer.info("Trace saved: " + traceFile);
            }
            context.addTurn(ChatMessage.Role.USER, task);
            context.addTurn(ChatMessage.Role.ASSISTANT, summary.toString().trim());
            return summary.toString().trim();
        }
        context.invalidateStructure();

        // Stage 4: Build/Test Verification & Targeted AST Symbol Repair (strictly scoped to modified files)
        for (int repair = 0; repair <= MAX_BUILD_REPAIR_ROUNDS; repair++) {
            RunBuildTestTool.BuildRunResult verifyRes = buildTestTool.runStructured("test", "");
            String verifyOut = verifyRes.formattedOutput();
            printer.println(verifyOut);
            summary.append("\nVerification:\n").append(verifyOut).append('\n');
            trace.append("## Stage 4: Verification (round ").append(repair + 1).append(")\n```text\n")
                    .append(verifyOut).append("\n```\n\n");
            if (verifyRes.passed() || verifyRes.declined()) {
                break;
            }
            if (repair >= MAX_BUILD_REPAIR_ROUNDS) {
                break;
            }

            List<LogIssue> issues = verifyRes.issues();
            PlannedFileStep repairStep = pickRepairTarget(issues, steps, modifiedRelPaths, guard);
            if (repairStep == null) {
                break;
            }
            printer.warn("Stage 4 [REPAIR " + (repair + 1) + "/" + MAX_BUILD_REPAIR_ROUNDS
                    + "]: repairing " + repairStep.filePath() + " [" + repairStep.anchorSymbol() + "]...");
            String compilerFeedback = !issues.isEmpty()
                    ? LogIssue.formatIssues(issues, guard.root(), 1400)
                    : (verifyOut.length() > 1400 ? verifyOut.substring(0, 1400) : verifyOut);
            String effectiveSlice = priorStepSignatures.isEmpty()
                    ? bm25Slice
                    : "Updated/Created Earlier in This Task:\n" + priorStepSignatures + "\n" + bm25Slice;
            String repairOutcome = executeStage3FileStep(
                    task, repairStep, effectiveSlice, codingModel, compilerFeedback, trace, token);
            printer.info(repairOutcome);
            summary.append("- Repair: ").append(repairOutcome).append('\n');
            if (!repairOutcome.startsWith("Applied edit")) {
                break;
            }
            appendUpdatedFileSignature(guard, repairStep.filePath(), priorStepSignatures);
            context.invalidateStructure();
        }

        Path traceFile = writeTraceQuietly(guard.root(), trace);
        if (traceFile != null) {
            printer.info("Trace saved: " + traceFile);
        }

        String finalOut = summary.toString().trim();
        context.addTurn(ChatMessage.Role.USER, task);
        context.addTurn(ChatMessage.Role.ASSISTANT, finalOut);
        return finalOut;
    }

    private List<PlannedFileStep> runStage2Routing(
            String task,
            String bm25Slice,
            String modelName,
            StringBuilder trace,
            CancellationToken token) throws IOException {
        printer.phaseBanner("ROUTE", modelName);
        String pinned = context.formatPinnedBrief(900);

        StringBuilder userMsg = new StringBuilder();
        userMsg.append("Relevant Repo Classes (AST signatures):\n").append(bm25Slice).append("\n\n");
        if (!pinned.isEmpty()) {
            userMsg.append("Pinned Context / Logs:\n").append(pinned).append("\n\n");
        }
        userMsg.append("Feature / Coding Request: ").append(task);

        String systemPrompt = """
                You route a Java coding request to 1-3 ordered file edits.
                Rules:
                - Order dependency/new files FIRST, then registration/caller files SECOND.
                - Use exact relative paths under src/main/java/... (e.g. src/main/java/com/ecco/tools/ClearContextTool.java).
                - Do NOT route edits to immutable data records (like ChatMessage) unless the user specifically asks to change that record.
                - Set anchorSymbol to the exact method name to edit, or the class name when adding a new method or creating a new file.
                - Only set clarifyingQuestion (and leave orderedFiles empty) if the request is genuinely ambiguous and cannot be inferred from the repo map.
                """;

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.of(ChatMessage.Role.SYSTEM, systemPrompt));
        messages.add(ChatMessage.of(ChatMessage.Role.USER, userMsg.toString()));

        ChatTurnResult res = client.chatStructured(
                modelName, messages, routingJsonSchema(), ROUTING_MAX_TOKENS, createLoadObserver(), token);
        printMetrics("route", res.metrics());
        trace.append("## Stage 2: Routing JSON\n```json\n").append(res.content()).append("\n```\n\n");

        RoutingDecision decision = parseRoutingDecision(res.content());
        if (decision.orderedFiles.isEmpty() && !decision.clarifyingQuestion.isEmpty()) {
            Optional<Tool> askTool = tools.find("ask_user");
            if (askTool.isPresent() && askTool.get() instanceof AskUserTool ask) {
                String answer = ask.execute(Map.of("question", decision.clarifyingQuestion));
                messages.add(ChatMessage.of(ChatMessage.Role.ASSISTANT, res.content()));
                messages.add(ChatMessage.of(ChatMessage.Role.USER, answer + "\nNow output orderedFiles."));
                ChatTurnResult clarified = client.chatStructured(
                        modelName, messages, routingJsonSchema(), ROUTING_MAX_TOKENS, createLoadObserver(), token);
                printMetrics("route", clarified.metrics());
                decision = parseRoutingDecision(clarified.content());
            }
        }
        return decision.orderedFiles;
    }

    private String executeStage3FileStep(
            String overallTask,
            PlannedFileStep step,
            String bm25Slice,
            String modelName,
            String compilerFeedback,
            StringBuilder trace,
            CancellationToken token) throws IOException {
        WorkspaceGuard guard = context.guard();
        Path resolvedPath = resolveStepPath(guard, step.filePath());
        boolean exists = Files.isRegularFile(resolvedPath);
        String relPath = guard.relativize(resolvedPath).replace('\\', '/');
        String existingSource = exists ? Files.readString(resolvedPath, StandardCharsets.UTF_8) : "";

        printer.phaseBanner("SPLICE", relPath + " [" + step.anchorSymbol() + "]");

        String fileContextPacket = buildFileContextPacket(
                guard.root(), resolvedPath, relPath, exists, existingSource, step.anchorSymbol(), step.changeSummary(), bm25Slice);

        String systemPrompt = exists
                ? """
                  You generate a single deterministic Java 21 AST splice for ONE file.
                  Choose operation:
                  - "REPLACE_SYMBOL": replace ONE existing method/constructor named in targetSymbol with javaCode (exact existing method name, single method only).
                  - "INSERT_MEMBER": insert ONE brand-new method or field inside the class (never redeclare constructors, existing methods, or the enclosing class/record).
                  - "REPLACE_LINES": replace exact line numbers startLine..endLine (inclusive) shown in Anchor Source with javaCode.
                  Rules:
                  - Put any needed new imports in importsToAdd (fully-qualified class names, no 'import ' prefix needed).
                  - Only use real types visible in the file or Collaborator Signatures (never invent fake types).
                  - Do NOT write TODOs, stubs, or thinking-out-loud comments; write real working Java 21 code.
                  """
                : """
                  You create a brand-new Java 21 source file.
                  Set operation="NEW_FILE", put required imports in importsToAdd, and put the complete class declaration (implementing required interfaces completely) in javaCode.
                  Do NOT write placeholder TODOs; implement every required interface method cleanly.
                  """;

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Overall Goal: ").append(overallTask).append('\n');
        userPrompt.append("This File Step: ").append(step.changeSummary()).append('\n');
        userPrompt.append("Target File: ").append(relPath).append('\n');
        userPrompt.append("Anchor Symbol: ").append(step.anchorSymbol()).append("\n\n");
        userPrompt.append(fileContextPacket);
        if (compilerFeedback != null && !compilerFeedback.isBlank()) {
            userPrompt.append("\n\nCompiler / Test Errors to Fix:\n").append(compilerFeedback);
        }

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.of(ChatMessage.Role.SYSTEM, systemPrompt));
        messages.add(ChatMessage.of(ChatMessage.Role.USER, userPrompt.toString()));

        int maxTokens = exists ? EDIT_METHOD_MAX_TOKENS : NEW_FILE_MAX_TOKENS;
        ChatTurnResult turn = client.chatStructured(
                modelName, messages, editJsonSchema(), maxTokens, createLoadObserver(), token);
        printMetrics("splice", turn.metrics());

        SpliceRequest req = parseSpliceRequest(turn.content(), exists, step.anchorSymbol());
        SpliceResult spliced = splicer.splice(guard.root(), resolvedPath, relPath, exists, existingSource, req);

        trace.append("## Stage 3: ").append(relPath).append(" [").append(step.anchorSymbol()).append("]\n")
                .append("Raw JSON:\n```json\n").append(turn.content()).append("\n```\n")
                .append("Splice op: ").append(spliced.appliedOperationSummary()).append('\n');

        // Immediate in-memory AST + duplicate-member + javac gate: auto-heal once before prompting user
        if (!spliced.isSyntaxValid()) {
            trace.append("Gate errors (attempt 1):\n- ").append(String.join("\n- ", spliced.syntaxErrors())).append("\n\n");
            printer.warn("  In-memory AST/javac gate caught error (" + spliced.syntaxErrors().get(0)
                    + ") — running 1 fast JSON repair...");
            messages.add(ChatMessage.of(ChatMessage.Role.ASSISTANT, turn.content()));
            messages.add(ChatMessage.of(
                    ChatMessage.Role.USER,
                    "AST / javac check failed after splicing:\n" + String.join("\n", spliced.syntaxErrors())
                            + "\nReturn corrected JSON fixing every error above (no duplicate methods/constructors, no invented types, valid Java 21 syntax)."));
            ChatTurnResult retryTurn = client.chatStructured(
                    modelName, messages, editJsonSchema(), maxTokens, createLoadObserver(), token);
            printMetrics("gate-fix", retryTurn.metrics());
            SpliceRequest retryReq = parseSpliceRequest(retryTurn.content(), exists, step.anchorSymbol());
            spliced = splicer.splice(guard.root(), resolvedPath, relPath, exists, existingSource, retryReq);
            trace.append("Repair JSON:\n```json\n").append(retryTurn.content()).append("\n```\n")
                    .append("Repair op: ").append(spliced.appliedOperationSummary()).append('\n');
        }

        if (!spliced.isSyntaxValid()) {
            trace.append("Gate REJECTED edit:\n- ").append(String.join("\n- ", spliced.syntaxErrors())).append("\n\n");
            return "Skipped invalid edit to " + relPath + " (AST/javac gate: " + spliced.syntaxErrors().get(0) + ").";
        }

        String applyOut = editTool.applyPreparedContent(relPath, spliced.splicedSource(), !exists);
        trace.append("Outcome: ").append(applyOut).append("\n\n");
        return applyOut;
    }

    private static void appendUpdatedFileSignature(WorkspaceGuard guard, String rawPath, StringBuilder dest) {
        try {
            Path resolved = resolveStepPath(guard, rawPath);
            if (!Files.isRegularFile(resolved)) {
                return;
            }
            String src = Files.readString(resolved, StandardCharsets.UTF_8);
            ParseCheckResult parsed = JavaAstRepoMapper.parseSingleSource(guard.root(), resolved, src);
            if (parsed.outline() == null) {
                return;
            }
            dest.append(parsed.outline().relativePath()).append('\n');
            for (TypeOutline t : parsed.outline().types()) {
                dest.append("  ").append(t.kind()).append(' ').append(t.name());
                if (!t.headerClause().isEmpty()) {
                    dest.append(' ').append(t.headerClause());
                }
                dest.append('\n');
                for (String m : t.signatures()) {
                    dest.append("    ").append(m).append('\n');
                }
            }
        } catch (IOException ignored) {
            // Best-effort signature propagation between steps.
        }
    }

    private static String buildFileContextPacket(
            Path root,
            Path file,
            String relPath,
            boolean exists,
            String existingSource,
            String anchorSymbol,
            String changeSummary,
            String bm25Slice) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (!exists) {
            sb.append("File does not exist yet (will create ").append(relPath).append(").\n\n");
            sb.append("Collaborator Signatures:\n").append(bm25Slice);
            return sb.toString();
        }

        ParseCheckResult parsed = JavaAstRepoMapper.parseSingleSource(root, file, existingSource);
        FileOutline outline = parsed.outline();
        String[] lines = existingSource.replace("\r\n", "\n").split("\n", -1);
        int classStartLine = 1;

        if (outline != null) {
            sb.append("Package: ").append(outline.packageName()).append('\n');
            for (TypeOutline t : outline.types()) {
                if (classStartLine == 1 && t.startLine() > 0) {
                    classStartLine = t.startLine();
                }
                sb.append("Type: ").append(t.kind()).append(' ').append(t.name());
                if (!t.headerClause().isEmpty()) {
                    sb.append(' ').append(t.headerClause());
                }
                sb.append(" (L").append(t.startLine()).append("-L").append(t.endLine()).append(")\n");
                if (!t.fieldDeclarations().isEmpty()) {
                    List<String> fields = t.fieldDeclarations();
                    sb.append("Fields: ")
                            .append(String.join(", ", fields.subList(0, Math.min(18, fields.size()))))
                            .append('\n');
                }
                if (!t.signatures().isEmpty()) {
                    List<String> methods = t.signatures();
                    sb.append("Methods: ")
                            .append(String.join("; ", methods.subList(0, Math.min(20, methods.size()))))
                            .append('\n');
                }
            }
        }

        // Locate anchor method or fallback to class declaration start (skipping import bloat)
        MemberSpan matchedMember = findAnchorMember(outline, anchorSymbol, changeSummary);
        sb.append("\nAnchor Source:\n");
        if (matchedMember != null) {
            int s = Math.max(1, matchedMember.startLine());
            int e = Math.min(lines.length, Math.min(matchedMember.endLine(), s + 85));
            appendNumberedLines(sb, lines, s, e);
            if (matchedMember.endLine() > e) {
                sb.append("... (method continues to L").append(matchedMember.endLine())
                        .append("; use REPLACE_LINES with startLine..endLine for surgical edits)\n");
            }
        } else {
            int s = Math.max(1, classStartLine);
            int e = Math.min(lines.length, s + 65);
            appendNumberedLines(sb, lines, s, e);
        }

        sb.append("\nCollaborator Signatures:\n").append(bm25Slice);
        return sb.toString();
    }

    private static MemberSpan findAnchorMember(FileOutline outline, String anchorSymbol, String changeSummary) {
        if (outline == null) {
            return null;
        }
        String clean = "";
        if (anchorSymbol != null && !anchorSymbol.isBlank()) {
            clean = anchorSymbol.contains("#")
                    ? anchorSymbol.substring(anchorSymbol.lastIndexOf('#') + 1).trim()
                    : anchorSymbol.trim();
            int paren = clean.indexOf('(');
            if (paren > 0) {
                clean = clean.substring(0, paren).trim();
            }
        }
        MemberSpan best = null;
        if (!clean.isEmpty()) {
            for (TypeOutline t : outline.types()) {
                for (MemberSpan ms : t.memberSpans()) {
                    if (ms.name().equalsIgnoreCase(clean)) {
                        if (best == null || (ms.endOffset() - ms.startOffset()) > (best.endOffset() - best.startOffset())) {
                            best = ms;
                        }
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        // Fallback: check if changeSummary or partial anchorSymbol names an existing member
        String summaryLower = changeSummary == null ? "" : changeSummary.toLowerCase(Locale.ROOT);
        String cleanLower = clean.toLowerCase(Locale.ROOT);
        for (TypeOutline t : outline.types()) {
            if (t.name().equalsIgnoreCase(clean)) {
                cleanLower = ""; // anchor was the class name itself
            }
            for (MemberSpan ms : t.memberSpans()) {
                String mLower = ms.name().toLowerCase(Locale.ROOT);
                if (mLower.length() >= 4
                        && ((!cleanLower.isEmpty() && (mLower.contains(cleanLower) || cleanLower.contains(mLower)))
                                || summaryLower.contains(mLower))) {
                    if (best == null || (ms.endOffset() - ms.startOffset()) > (best.endOffset() - best.startOffset())) {
                        best = ms;
                    }
                }
            }
        }
        return best;
    }

    private static void appendNumberedLines(StringBuilder sb, String[] lines, int startLine, int endLine) {
        for (int ln = startLine; ln <= endLine && ln <= lines.length; ln++) {
            sb.append(String.format("%4d | %s\n", ln, lines[ln - 1]));
        }
    }

    private static Path resolveStepPath(WorkspaceGuard guard, String rawPath) throws IOException {
        List<Path> existing = guard.findExistingMatches(rawPath);
        if (existing.size() == 1) {
            return existing.get(0);
        }
        return guard.resolveInside(rawPath);
    }

    private PlannedFileStep pickRepairTarget(
            List<LogIssue> issues,
            List<PlannedFileStep> originalSteps,
            Set<String> modifiedRelPaths,
            WorkspaceGuard guard) {
        // Only repair files actually modified in Stage 3 (never mutate unrelated test files!)
        for (LogIssue issue : issues) {
            if (issue.primarySourceFile() != null && Files.isRegularFile(issue.primarySourceFile())) {
                String rel = guard.relativize(issue.primarySourceFile()).replace('\\', '/');
                if (!modifiedRelPaths.contains(rel)) {
                    continue;
                }
                String anchor = findEnclosingMemberAtLine(guard.root(), issue.primarySourceFile(), issue.primaryLine());
                return new PlannedFileStep(rel, anchor, "Fix compiler/test error: " + issue.message());
            }
        }
        for (PlannedFileStep step : originalSteps) {
            if (modifiedRelPaths.contains(step.filePath().replace('\\', '/'))) {
                return step;
            }
        }
        return null;
    }

    private Path writeTraceQuietly(Path projectRoot, StringBuilder trace) {
        if (tracesDir == null) {
            return null;
        }
        try {
            Files.createDirectories(tracesDir);
            String projName = projectRoot.getFileName() != null
                    ? projectRoot.getFileName().toString().replaceAll("[^a-zA-Z0-9._-]", "_")
                    : "project";
            Path out = tracesDir.resolve(projName + "-" + LocalDateTime.now().format(TRACE_TS) + ".md");
            Files.writeString(out, trace.toString(), StandardCharsets.UTF_8);
            return out;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String findEnclosingMemberAtLine(Path root, Path file, int line) {
        if (line <= 0) {
            return "";
        }
        try {
            String src = Files.readString(file, StandardCharsets.UTF_8);
            ParseCheckResult parsed = JavaAstRepoMapper.parseSingleSource(root, file, src);
            if (parsed.outline() != null) {
                for (TypeOutline t : parsed.outline().types()) {
                    for (MemberSpan ms : t.memberSpans()) {
                        if (line >= ms.startLine() && line <= ms.endLine()) {
                            return ms.name();
                        }
                    }
                    if (line >= t.startLine() && line <= t.endLine()) {
                        return t.name();
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall back to empty anchor.
        }
        return "";
    }

    private static String formatSlice(List<RankedFile> files, int maxChars) {
        return JavaAstRepoMapper.formatCompactSlice(files, maxChars, BM25_MAX_CHARS_PER_FILE);
    }

    private record RoutingDecision(String clarifyingQuestion, List<PlannedFileStep> orderedFiles) {}

    static RoutingDecision parseRoutingDecision(String rawJson) {
        JsonObject obj = parseJsonObjectRelaxed(rawJson);
        if (obj == null) {
            return new RoutingDecision("", List.of());
        }
        String question = getString(obj, "clarifyingQuestion");
        List<PlannedFileStep> steps = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        if (obj.has("orderedFiles") && obj.get("orderedFiles").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("orderedFiles")) {
                if (!el.isJsonObject()) {
                    continue;
                }
                JsonObject item = el.getAsJsonObject();
                String path = getString(item, "filePath").trim();
                String anchor = getString(item, "anchorSymbol").trim();
                String summary = getString(item, "changeSummary").trim();
                if (!path.isBlank() && seenKeys.add(path + "#" + anchor)) {
                    steps.add(new PlannedFileStep(path, anchor, summary));
                    if (steps.size() >= 3) {
                        break;
                    }
                }
            }
        }
        return new RoutingDecision(question, steps);
    }

    static SpliceRequest parseSpliceRequest(String rawJson, boolean fileExists, String defaultTargetSymbol) {
        JsonObject obj = parseJsonObjectRelaxed(rawJson);
        if (obj == null) {
            return new SpliceRequest(
                    fileExists ? Operation.REPLACE_SYMBOL : Operation.NEW_FILE,
                    defaultTargetSymbol,
                    0,
                    0,
                    List.of(),
                    rawJson == null ? "" : rawJson);
        }
        Operation op = Operation.fromString(getString(obj, "operation"), fileExists);
        String targetSym = getString(obj, "targetSymbol");
        if (targetSym.isBlank()) {
            targetSym = defaultTargetSymbol;
        }
        int startLine = getInt(obj, "startLine");
        int endLine = getInt(obj, "endLine");
        List<String> imports = new ArrayList<>();
        if (obj.has("importsToAdd") && obj.get("importsToAdd").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("importsToAdd")) {
                if (el != null && el.isJsonPrimitive()) {
                    String imp = el.getAsString().trim();
                    if (!imp.isEmpty()) {
                        imports.add(imp);
                    }
                }
            }
        }
        String code = getString(obj, "javaCode");
        return new SpliceRequest(op, targetSym, startLine, endLine, imports, code);
    }

    static JsonObject parseJsonObjectRelaxed(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = DiffParser.stripThinkingBlocks(raw).trim();
        cleaned = JavaAstSplicer.stripMarkdownFences(cleaned);
        int firstBrace = cleaned.indexOf('{');
        int lastBrace = cleaned.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            cleaned = cleaned.substring(firstBrace, lastBrace + 1);
        }
        try {
            JsonElement parsed = JsonParser.parseString(cleaned);
            return parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static JsonObject routingJsonSchema() {
        JsonObject itemProps = new JsonObject();
        itemProps.add("filePath", typeObj("string"));
        itemProps.add("anchorSymbol", typeObj("string"));
        itemProps.add("changeSummary", typeObj("string"));

        JsonArray itemReq = new JsonArray();
        itemReq.add("filePath");
        itemReq.add("anchorSymbol");
        itemReq.add("changeSummary");

        JsonObject itemSchema = new JsonObject();
        itemSchema.addProperty("type", "object");
        itemSchema.add("properties", itemProps);
        itemSchema.add("required", itemReq);

        JsonObject arraySchema = new JsonObject();
        arraySchema.addProperty("type", "array");
        arraySchema.addProperty("maxItems", 3);
        arraySchema.add("items", itemSchema);

        JsonObject rootProps = new JsonObject();
        rootProps.add("clarifyingQuestion", typeObj("string"));
        rootProps.add("orderedFiles", arraySchema);

        JsonArray rootReq = new JsonArray();
        rootReq.add("orderedFiles");

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", rootProps);
        schema.add("required", rootReq);
        return schema;
    }

    public static JsonObject editJsonSchema() {
        JsonObject opSchema = new JsonObject();
        opSchema.addProperty("type", "string");
        JsonArray enumVals = new JsonArray();
        enumVals.add("REPLACE_SYMBOL");
        enumVals.add("INSERT_MEMBER");
        enumVals.add("REPLACE_LINES");
        enumVals.add("NEW_FILE");
        opSchema.add("enum", enumVals);

        JsonObject importsSchema = new JsonObject();
        importsSchema.addProperty("type", "array");
        importsSchema.add("items", typeObj("string"));

        JsonObject props = new JsonObject();
        props.add("operation", opSchema);
        props.add("targetSymbol", typeObj("string"));
        props.add("startLine", typeObj("integer"));
        props.add("endLine", typeObj("integer"));
        props.add("importsToAdd", importsSchema);
        props.add("javaCode", typeObj("string"));

        JsonArray req = new JsonArray();
        req.add("operation");
        req.add("importsToAdd");
        req.add("javaCode");

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", props);
        schema.add("required", req);
        return schema;
    }

    private static JsonObject typeObj(String type) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        return o;
    }

    private static String getString(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() && obj.get(key).isJsonPrimitive()
                ? obj.get(key).getAsString()
                : "";
    }

    private static int getInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
            return 0;
        }
        try {
            return obj.get(key).getAsInt();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private InferenceObserver createLoadObserver() {
        return new InferenceObserver() {
            private boolean announcedColdLoad = false;

            @Override
            public void onProcessingPrompt(boolean warmInMemory) {
                if (!warmInMemory) {
                    announcedColdLoad = true;
                    printer.info("  (loading model onto Metal GPU...)");
                }
            }

            @Override
            public void onModelLoaded() {
                if (announcedColdLoad) {
                    printer.info("  (model warm on Metal GPU)");
                }
            }
        };
    }

    private void printMetrics(String stage, ChatMetrics metrics) {
        if (metrics != null && metrics.hasData()) {
            printer.info(String.format(
                    Locale.ROOT,
                    "[%s: prompt %d tok -> %d tok @ %.1f tok/s]",
                    stage,
                    metrics.promptTokens(),
                    metrics.outputTokens(),
                    metrics.outputTokensPerSecond()));
        }
    }
}
