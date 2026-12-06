package com.andare.agent;

import com.andare.lang.LanguagePack;
import com.andare.lang.LogIssue;
import com.andare.lang.ProjectStructure;
import com.andare.lang.SourceSymbol;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.ModelClient;
import com.andare.model.ToolCall;
import com.andare.model.ToolDefinition;
import com.andare.tools.ApprovalPrompt;
import com.andare.tools.EditFileTool;
import com.andare.tools.ProjectStructureTool;
import com.andare.tools.ReadFileTool;
import com.andare.tools.RunBuildTestTool;
import com.andare.tools.ToolRegistry;
import com.andare.tools.UndoHistory;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DualModelOrchestratorTest {

    @Test
    void sequencesPlannerUnloadCoderApplyAndVerify(@TempDir Path root) throws IOException {
        Path app = root.resolve("App.java");
        Files.writeString(app, "public class App {\n    int value() { return 1; }\n}\n");

        LanguagePack pack = new LanguagePack() {
            @Override public String id() { return "java"; }
            @Override public String displayName() { return "Java"; }
            @Override public Set<String> fileExtensions() { return Set.of(".java"); }
            @Override public boolean detectProject(Path dir) { return true; }
            @Override public ProjectStructure analyzeProject(Path dir) {
                return new ProjectStructure("java", "Maven", "Java 21", dir,
                        List.of(), List.of(dir), List.of(), List.of(), Map.of(), List.of(), Map.of());
            }
            @Override public List<SourceSymbol> parseFile(Path file, String content) { return List.of(); }
            @Override public List<LogIssue> parseLog(String logContent, Path projectRoot) { return List.of(); }
            @Override public Optional<List<String>> defaultBuildCommand(Path dir) {
                return Optional.of(List.of("/bin/sh", "-c", "echo build-ok"));
            }
            @Override public Optional<List<String>> defaultTestCommand(Path dir, String targetTest) {
                return Optional.of(List.of("/bin/sh", "-c", "echo tests-passed"));
            }
        };

        List<String> events = new ArrayList<>();
        ModelClient fakeClient = new ModelClient() {
            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("ministral", "codestral"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }

            @Override
            public void unloadModel(String modelName) {
                events.add("unload:" + modelName);
            }

            @Override
            public ChatTurnResult chatWithTools(
                    String modelName, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                events.add("chat:" + modelName);
                if ("ministral".equals(modelName)) {
                    return new ChatTurnResult("""
                            Files: App.java
                            Steps:
                            1. Return 42 instead of 1 in App.java
                            Verify: AppTest
                            """, List.of(), ChatMetrics.empty());
                }
                return new ChatTurnResult("""
                        <<<EDIT App.java
                        <<<SEARCH
                            int value() { return 1; }
                        ===
                            int value() { return 42; }
                        >>>REPLACE
                        >>>END
                        """, List.of(), ChatMetrics.empty());
            }
        };

        WorkspaceGuard guard = new WorkspaceGuard(root);
        UndoHistory undo = new UndoHistory();
        SessionContext ctx = new SessionContext(guard, pack, undo);
        ApprovalPrompt alwaysApprove = (title, details, warn) -> true;
        EditFileTool editTool = new EditFileTool(guard, undo, alwaysApprove, false);
        RunBuildTestTool buildTestTool = new RunBuildTestTool(guard, pack, alwaysApprove);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new ProjectStructureTool(guard, pack));
        registry.register(new ReadFileTool(guard));
        registry.register(editTool);
        registry.register(buildTestTool);

        RepoMapper preCachedMapper = new RepoMapper(root.resolve("maps"));
        Files.createDirectories(root.resolve("maps"));
        Files.writeString(preCachedMapper.mapFileFor(guard.root()), "## Entrypoints\nApp.java\n");

        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);
        DualModelOrchestrator orchestrator = new DualModelOrchestrator(
                fakeClient, ctx, registry, editTool, buildTestTool, printer, preCachedMapper);

        String result = orchestrator.runCodeTask(
                "Change value() to return 42",
                "ministral",
                "codestral",
                true,
                CancellationToken.none());

        assertEquals(
                List.of("chat:ministral", "unload:ministral", "chat:codestral", "unload:codestral"),
                events);
        assertTrue(Files.readString(app).contains("return 42;"));
        assertTrue(result.contains("PASSED (exit 0)"));
    }

    @Test
    void carriesPlannerToolFindingsToCoderAndStreamsCoderTokens(@TempDir Path root) throws IOException {
        Path pkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path app = pkg.resolve("App.java");
        Files.writeString(app, "package com.acme;\npublic class App {\n    int value() { return 1; }\n}\n");

        LanguagePack pack = new LanguagePack() {
            @Override public String id() { return "java"; }
            @Override public String displayName() { return "Java"; }
            @Override public Set<String> fileExtensions() { return Set.of(".java"); }
            @Override public boolean detectProject(Path dir) { return true; }
            @Override public ProjectStructure analyzeProject(Path dir) {
                return new ProjectStructure("java", "Maven", "Java 21", dir,
                        List.of(), List.of(dir), List.of(), List.of(), Map.of(), List.of(), Map.of());
            }
            @Override public List<SourceSymbol> parseFile(Path file, String content) { return List.of(); }
            @Override public List<LogIssue> parseLog(String logContent, Path projectRoot) { return List.of(); }
            @Override public Optional<List<String>> defaultBuildCommand(Path dir) { return Optional.empty(); }
            @Override public Optional<List<String>> defaultTestCommand(Path dir, String targetTest) {
                return Optional.empty();
            }
        };

        List<String> coderPromptCaptured = new ArrayList<>();
        ModelClient fakeClient = new ModelClient() {
            int plannerRound = 0;

            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("ministral", "codestral"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }

            @Override
            public ChatTurnResult chatWithTools(
                    String modelName, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                if ("ministral".equals(modelName)) {
                    if (plannerRound++ == 0) {
                        return new ChatTurnResult("", List.of(new ToolCall("read_file", Map.of("path", "App.java"))),
                                ChatMetrics.empty());
                    }
                    // Planner omits .java file path in text, yet its read_file finding must reach Coder!
                    return new ChatTurnResult("Steps:\n1. Update value method", List.of(), ChatMetrics.empty());
                }
                coderPromptCaptured.add(msgs.get(msgs.size() - 1).content());
                String reply = "No edits needed.";
                tc.accept(reply);
                return new ChatTurnResult(reply, List.of(), ChatMetrics.empty());
            }
        };

        WorkspaceGuard guard = new WorkspaceGuard(root);
        UndoHistory undo = new UndoHistory();
        SessionContext ctx = new SessionContext(guard, pack, undo);
        ApprovalPrompt alwaysApprove = (title, details, warn) -> true;
        EditFileTool editTool = new EditFileTool(guard, undo, alwaysApprove, false);
        RunBuildTestTool buildTestTool = new RunBuildTestTool(guard, pack, alwaysApprove);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(guard));
        registry.register(editTool);
        registry.register(buildTestTool);

        RepoMapper preCachedMapper = new RepoMapper(root.resolve("maps"));
        Files.createDirectories(root.resolve("maps"));
        Files.writeString(preCachedMapper.mapFileFor(guard.root()), "## Entrypoints\nApp.java\n");

        StringWriter outBuf = new StringWriter();
        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(outBuf), false);
        DualModelOrchestrator orchestrator = new DualModelOrchestrator(
                fakeClient, ctx, registry, editTool, buildTestTool, printer, preCachedMapper);

        orchestrator.runCodeTask("Inspect App", "ministral", "codestral", true, CancellationToken.none());
        assertEquals(1, coderPromptCaptured.size());
        assertTrue(coderPromptCaptured.get(0).contains("int value() { return 1; }"));
        assertTrue(outBuf.toString().contains("No edits needed."));
    }

    @Test
    void coderAppliesEditsViaNativeEditFileToolCall(@TempDir Path root) throws IOException {
        Path pkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Path app = pkg.resolve("App.java");
        Files.writeString(app, "package com.acme;\npublic class App {\n    int value() { return 1; }\n}\n");

        LanguagePack pack = new LanguagePack() {
            @Override public String id() { return "java"; }
            @Override public String displayName() { return "Java"; }
            @Override public Set<String> fileExtensions() { return Set.of(".java"); }
            @Override public boolean detectProject(Path dir) { return true; }
            @Override public ProjectStructure analyzeProject(Path dir) {
                return new ProjectStructure("java", "Maven", "Java 21", dir,
                        List.of(), List.of(dir), List.of(), List.of(), Map.of(), List.of(), Map.of());
            }
            @Override public List<SourceSymbol> parseFile(Path file, String content) { return List.of(); }
            @Override public List<LogIssue> parseLog(String logContent, Path projectRoot) { return List.of(); }
            @Override public Optional<List<String>> defaultBuildCommand(Path dir) { return Optional.empty(); }
            @Override public Optional<List<String>> defaultTestCommand(Path dir, String targetTest) {
                return Optional.of(List.of("/bin/sh", "-c", "echo ok"));
            }
        };

        ModelClient fakeClient = new ModelClient() {
            int coderRound = 0;

            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("liquid"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }

            @Override
            public ChatTurnResult chatWithTools(
                    String modelName, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                if (coderRound == 0 && defs.stream().anyMatch(d -> "edit_file".equals(d.name()))) {
                    coderRound++;
                    return new ChatTurnResult("", List.of(new ToolCall("edit_file", Map.of(
                            "path", "src/main/java/com/acme/App.java",
                            "mode", "overwrite",
                            "replace", "package com.acme;\npublic class App {\n    int value() { return 99; }\n}\n"))),
                            ChatMetrics.empty());
                }
                if (coderRound > 0) {
                    return new ChatTurnResult("Updated App.java.", List.of(), ChatMetrics.empty());
                }
                return new ChatTurnResult("Files: src/main/java/com/acme/App.java\nSteps:\n1. Return 99",
                        List.of(), ChatMetrics.empty());
            }
        };

        WorkspaceGuard guard = new WorkspaceGuard(root);
        UndoHistory undo = new UndoHistory();
        SessionContext ctx = new SessionContext(guard, pack, undo);
        ApprovalPrompt alwaysApprove = (title, details, warn) -> true;
        EditFileTool editTool = new EditFileTool(guard, undo, alwaysApprove, false);
        RunBuildTestTool buildTestTool = new RunBuildTestTool(guard, pack, alwaysApprove);

        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(guard));
        registry.register(editTool);
        registry.register(buildTestTool);

        RepoMapper preCachedMapper = new RepoMapper(root.resolve("maps"));
        Files.createDirectories(root.resolve("maps"));
        Files.writeString(preCachedMapper.mapFileFor(guard.root()), "## Entrypoints\nApp.java\n");

        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);
        DualModelOrchestrator orchestrator = new DualModelOrchestrator(
                fakeClient, ctx, registry, editTool, buildTestTool, printer, preCachedMapper);

        String result = orchestrator.runCodeTask("Return 99", "liquid", "liquid", false, CancellationToken.none());
        assertTrue(Files.readString(app).contains("return 99;"));
        assertTrue(result.contains("PASSED (exit 0)"));
    }
}
