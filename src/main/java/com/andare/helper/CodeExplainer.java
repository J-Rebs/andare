package com.andare.helper;

import com.andare.agent.SessionContext;
import com.andare.lang.ProjectStructure;
import com.andare.lang.SourceSymbol;
import com.andare.lang.java.JavaSourceParser;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.InferenceObserver;
import com.andare.model.ModelClient;
import com.andare.tools.ReadFileTool;
import com.andare.tools.ReadSymbolTool;
import com.andare.tools.SearchCodeTool;
import com.andare.tools.Tool;
import com.andare.tools.ToolRegistry;
import com.andare.ui.TerminalPrinter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Helper / Mentor Mode: builds a grounded study packet for a class, method, or
 * file slice and explains it clearly to help a developer who wants to code on
 * their own — strictly read-only with zero edit/write tools exposed.
 */
public final class CodeExplainer {

    private static final String MENTOR_SYSTEM_PROMPT = """
            You are Andare in Helper / Mentor Mode.
            Your goal is to teach and explain Java code segments and project architecture
            so the user can understand the codebase and write code on their own.
            Do NOT emit <<<EDIT blocks or try to modify files. Stay strictly read-only and grounded
            in the provided source lines, callers, and tests.

            Structure every explanation clearly with these 5 sections:
            1. **Role & Collaborators** — what this class/method is responsible for and what it talks to.
            2. **Line-by-Line Walkthrough** — plain-English trace referencing exact line numbers.
            3. **Java Concepts & Design Choices** — why these types/patterns/APIs are used here.
            4. **Watch-outs & Edge Cases** — subtle behavior, null/error handling, or invariants.
            5. **Try It Yourself** — 2-3 small, concrete exercises or next steps for the user to try coding.
            """;

    private static final String REPO_GUIDE_SYSTEM_PROMPT = """
            You are Andare in Helper / Repo-Guide Mode.
            You are given a deterministic JDK 21 AST Repo Map (hub classes sorted first by `used_by`
            and PageRank centrality, with exact method signatures and `calls:` edges) plus project structure.
            Stay strictly grounded in the provided AST map — NEVER invent classes or methods not shown.

            Explain the repository so the user knows exactly how to prompt Andare to add new features:
            1. **Architecture & Hub Classes** — entrypoints, CLI/REPL loop, and core state/memory owners.
            2. **Extension Points (Exact Anchors)** — exact `Class#method` names and interfaces where new commands, tools, or flags belong.
            3. **Prompting Cheat-Sheet for `/code`** — 3 concrete plain-English `/code <task>` prompts naming exact `Class#method` targets from this AST map (do NOT write raw Java code inside `/code` prompts).
            """;

    private final ModelClient client;
    private final SessionContext context;
    private final ToolRegistry tools;
    private final TerminalPrinter printer;
    private final JavaSourceParser javaParser = new JavaSourceParser();

    public CodeExplainer(
            ModelClient client,
            SessionContext context,
            ToolRegistry tools,
            TerminalPrinter printer) {
        this.client = client;
        this.context = context;
        this.tools = tools;
        this.printer = printer;
    }

    public String explain(
            String targetOrQuestion,
            String modelName,
            CancellationToken token) throws IOException {
        String raw = targetOrQuestion == null ? "" : targetOrQuestion.trim();
        boolean explicitOverview = isRepoOverviewKeyword(raw);
        if (raw.isEmpty()) {
            raw = context.lastFocusedTarget();
            if (raw.isEmpty()) {
                explicitOverview = true;
            }
        }

        if (explicitOverview) {
            return explainWithSystemAndPacket(
                    "repo",
                    REPO_GUIDE_SYSTEM_PROMPT,
                    buildRepoOverviewPacket(raw),
                    modelName,
                    List.of(),
                    false,
                    token);
        }

        String studyPacket = buildStudyPacket(raw);
        // If user asked a general repo question (no matching symbol/file resolved), include the AST repo map + guide prompt
        boolean isGeneralQuestion = !studyPacket.contains("Target Source:") && raw.contains(" ");
        if (isGeneralQuestion) {
            return explainWithSystemAndPacket(
                    raw,
                    REPO_GUIDE_SYSTEM_PROMPT,
                    buildRepoOverviewPacket(raw),
                    modelName,
                    List.of(),
                    false,
                    token);
        }

        return explainWithSystemAndPacket(
                raw,
                MENTOR_SYSTEM_PROMPT,
                studyPacket,
                modelName,
                tools.definitions(false),
                true,
                token);
    }

    private String explainWithSystemAndPacket(
            String focusLabel,
            String systemPrompt,
            String userPacket,
            String modelName,
            List<com.andare.model.ToolDefinition> toolDefs,
            boolean recordFocus,
            CancellationToken token) throws IOException {
        printer.phaseBanner("HELPER", modelName);

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.of(ChatMessage.Role.SYSTEM, systemPrompt));
        for (ChatMessage turn : context.recentTurns()) {
            messages.add(turn);
        }
        messages.add(ChatMessage.of(ChatMessage.Role.USER, userPacket));

        AtomicBoolean streamed = new AtomicBoolean(false);
        InferenceObserver loadObserver = new InferenceObserver() {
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

        ChatTurnResult result = client.withReplyBudget(1200)
                .chatWithTools(
                        modelName,
                        messages,
                        toolDefs,
                        piece -> {
                            if (!piece.isEmpty()) {
                                streamed.set(true);
                                printer.writer().print(piece);
                                printer.writer().flush();
                            }
                        },
                        loadObserver,
                        token);

        String reply = result.content();
        if (streamed.get()) {
            printer.writer().println();
            printer.writer().flush();
        } else {
            printer.println(reply);
        }
        ChatMetrics metrics = result.metrics();
        if (metrics != null && metrics.hasData()) {
            printer.info(String.format(
                    Locale.ROOT,
                    "[helper: prompt %d tok -> wrote %d tok @ %.1f tok/s]",
                    metrics.promptTokens(),
                    metrics.outputTokens(),
                    metrics.outputTokensPerSecond()));
        }
        if (recordFocus) {
            context.setLastFocusedTarget(focusLabel);
        }
        context.addTurn(ChatMessage.Role.USER, "Explain: " + focusLabel);
        context.addTurn(ChatMessage.Role.ASSISTANT, reply);
        return reply;
    }

    public String buildRepoOverviewPacket(String question) throws IOException {
        ProjectStructure structure = context.structure();
        Path root = context.guard().root();
        boolean hasQuestion = question != null && !question.isBlank() && !isRepoOverviewKeyword(question);
        String astMap = hasQuestion
                ? context.languagePack().buildBm25RepoSlice(root, question.trim(), 10, 4200)
                : context.languagePack().buildBm25RepoSlice(root, "Main Cli REPL command handler entrypoint", 10, 4200);
        StringBuilder packet = new StringBuilder();
        if (hasQuestion) {
            packet.append("User Question: ").append(question.trim()).append("\n\n");
        } else {
            packet.append("Goal: Summarize this repository's architecture, extension points, and exact Class#method targets so the user can write effective /code prompts.\n\n");
        }
        packet.append("Deterministic AST Repo Map (relevant & hub classes):\n")
                .append(astMap)
                .append("\n\nProject Summary:\n")
                .append(structure.toCompactSummary(1000));
        return packet.toString();
    }

    private static boolean isRepoOverviewKeyword(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return "repo".equals(norm)
                || "overview".equals(norm)
                || "all".equals(norm)
                || "architecture".equals(norm)
                || "this repo".equals(norm)
                || "explain repo".equals(norm)
                || "explain this repo".equals(norm);
    }

    public String buildStudyPacket(String targetOrQuestion) throws IOException {
        ProjectStructure structure = context.structure();
        StringBuilder packet = new StringBuilder();
        packet.append("User request / target: ").append(targetOrQuestion).append("\n\n");

        // Extract candidate target token (first token if user passed a full question + target)
        String firstToken = targetOrQuestion.split("\\s+")[0].trim();
        String snippet = tryResolveTargetSource(firstToken);
        if (!snippet.isEmpty()) {
            packet.append("Target Source:\n").append(snippet).append("\n\n");
            String symbolName = extractSymbolName(firstToken);
            String callers = findCallers(symbolName);
            if (!callers.isEmpty()) {
                packet.append("Workspace References / Callers:\n").append(callers).append("\n\n");
            }
            String testPairing = findMatchingTest(structure, firstToken);
            if (!testPairing.isEmpty()) {
                packet.append("Matching Unit Test: ").append(testPairing).append("\n\n");
            }
        }

        String pinned = context.formatPinnedBrief(1600);
        if (!pinned.isEmpty()) {
            packet.append("Pinned Context:\n").append(pinned).append("\n\n");
        }
        packet.append("Project Context:\n").append(structure.toCompactSummary(1200));
        return packet.toString();
    }

    private String tryResolveTargetSource(String target) {
        // 1. Check path:start-end or path
        String pathPart = target;
        String startLine = "1";
        String endLine = "120";
        int colon = target.indexOf(':');
        if (colon > 0) {
            pathPart = target.substring(0, colon);
            String range = target.substring(colon + 1);
            int dash = range.indexOf('-');
            if (dash > 0) {
                startLine = range.substring(0, dash);
                endLine = range.substring(dash + 1);
            } else {
                startLine = range;
                try {
                    endLine = String.valueOf(Integer.parseInt(range) + 60);
                } catch (NumberFormatException ignored) {
                    endLine = "120";
                }
            }
        }

        Optional<Tool> readFile = tools.find("read_file");
        if (readFile.isPresent() && readFile.get() instanceof ReadFileTool rf
                && (pathPart.contains("/") || pathPart.endsWith(".java") || colon > 0)) {
            try {
                String out = rf.execute(Map.of("path", pathPart, "start_line", startLine, "end_line", endLine));
                return enrichWithImports(pathPart, out);
            } catch (IOException ignored) {
                // Fall through to symbol lookup.
            }
        }

        Optional<Tool> readSym = tools.find("read_symbol");
        if (readSym.isPresent() && readSym.get() instanceof ReadSymbolTool rs) {
            try {
                String out = rs.execute(Map.of("symbol", target));
                if (!out.startsWith("Symbol not found")) {
                    List<SourceSymbol> matches = rs.findMatchingSymbols(
                            target.contains("#") ? target.substring(0, target.indexOf('#')) : target,
                            target.contains("#") ? target.substring(target.indexOf('#') + 1) : "");
                    if (!matches.isEmpty()) {
                        Path file = matches.get(0).file();
                        List<String> imports = javaParser.extractImports(Files.readString(file, StandardCharsets.UTF_8));
                        if (!imports.isEmpty()) {
                            return "Imports: " + String.join(", ", imports.subList(0, Math.min(12, imports.size())))
                                    + "\n" + out;
                        }
                    }
                    return out;
                }
            } catch (IOException ignored) {
                // Ignore and fall back.
            }
        }
        return "";
    }

    private String enrichWithImports(String pathPart, String fileOut) {
        try {
            Path resolved = context.guard().resolveExistingWithFuzzyMatch(pathPart);
            List<String> imports = javaParser.extractImports(Files.readString(resolved, StandardCharsets.UTF_8));
            if (!imports.isEmpty()) {
                return "Imports: " + String.join(", ", imports.subList(0, Math.min(12, imports.size())))
                        + "\n" + fileOut;
            }
        } catch (IOException ignored) {
            // Best-effort import enrichment.
        }
        return fileOut;
    }

    private String findCallers(String symbolName) {
        if (symbolName.isBlank() || symbolName.length() < 3) {
            return "";
        }
        Optional<Tool> search = tools.find("search_code");
        if (search.isPresent() && search.get() instanceof SearchCodeTool sc) {
            try {
                String raw = sc.execute(Map.of("query", symbolName));
                if (raw.startsWith("No matches")) {
                    return "";
                }
                String[] lines = raw.split("\n");
                StringBuilder sb = new StringBuilder();
                int count = Math.min(10, lines.length);
                for (int i = 0; i < count; i++) {
                    sb.append(lines[i]).append('\n');
                }
                return sb.toString().trim();
            } catch (IOException ignored) {
                return "";
            }
        }
        return "";
    }

    private static String findMatchingTest(ProjectStructure structure, String target) {
        String clean = extractSymbolName(target);
        for (Map.Entry<String, String> entry : structure.testPairings().entrySet()) {
            if (entry.getKey().contains(clean)) {
                return entry.getValue();
            }
        }
        return "";
    }

    private static String extractSymbolName(String target) {
        String s = target;
        int colon = s.indexOf(':');
        if (colon > 0) {
            s = s.substring(0, colon);
        }
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        if (s.endsWith(".java")) {
            s = s.substring(0, s.length() - 5);
        }
        int hash = s.indexOf('#');
        if (hash >= 0) {
            s = s.substring(hash + 1);
        }
        return s.trim();
    }
}
