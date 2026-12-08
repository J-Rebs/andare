package com.andare.agent;

import com.andare.lang.LogIssue;
import com.andare.lang.java.JavaLanguagePack;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.InferenceObserver;
import com.andare.model.ModelClient;
import com.andare.model.ToolDefinition;
import com.andare.model.profile.ModelPreset;
import com.andare.tools.ApprovalPrompt;
import com.andare.tools.EditFileTool;
import com.andare.tools.RunBuildTestTool;
import com.andare.tools.ToolRegistry;
import com.andare.tools.UndoHistory;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiquidCodingPipelineTest {

    @Test
    void runsFourStageBm25RouteAstSpliceAutoHealAndVerify(@TempDir Path root) throws IOException {
        Path toolsDir = root.resolve("src/main/java/com/ecco/tools");
        Path mainDir = root.resolve("src/main/java/com/ecco");
        Files.createDirectories(toolsDir);

        Files.writeString(toolsDir.resolve("Tool.java"), """
                package com.ecco.tools;
                import java.util.Map;
                public interface Tool {
                    String name();
                    String execute(Map<String, String> args);
                }
                """);
        Files.writeString(toolsDir.resolve("ToolRegistry.java"), """
                package com.ecco.tools;
                import java.util.ArrayList;
                import java.util.List;
                public class ToolRegistry {
                    private final List<Tool> tools = new ArrayList<>();
                    public void register(Tool tool) {
                        tools.add(tool);
                    }
                    public List<Tool> all() {
                        return tools;
                    }
                }
                """);
        Path cliFile = mainDir.resolve("ChatCli.java");
        Files.writeString(cliFile, """
                package com.ecco;
                import com.ecco.tools.ToolRegistry;
                public class ChatCli {
                    private final StringBuilder contextBuffer = new StringBuilder();
                    public ToolRegistry defaultToolRegistry() {
                        ToolRegistry reg = new ToolRegistry();
                        return reg;
                    }
                }
                """);

        Files.writeString(root.resolve("pom.xml"), "<project><artifactId>ecco</artifactId></project>\n");
        Path mvnw = root.resolve("mvnw");
        Files.writeString(mvnw, "#!/bin/sh\necho build-and-tests-green\n");
        Files.setPosixFilePermissions(mvnw, PosixFilePermissions.fromString("rwxr-xr-x"));

        JavaLanguagePack pack = new JavaLanguagePack();

        List<String> capturedUserPrompts = new ArrayList<>();
        AtomicInteger callSeq = new AtomicInteger();

        ModelClient fakeLiquidClient = new ModelClient() {
            @Override public String providerName() { return "ollama"; }
            @Override public String endpoint() { return "http://localhost:11434"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of(ModelPreset.LIQUID.modelId()); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }
            @Override public ChatTurnResult chatWithTools(
                    String m, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                return new ChatTurnResult("", List.of(), ChatMetrics.empty());
            }

            @Override
            public ChatTurnResult chatStructured(
                    String modelName,
                    List<ChatMessage> messages,
                    JsonObject jsonSchema,
                    int maxOutputTokens,
                    InferenceObserver observer,
                    CancellationToken cancellationToken) {
                capturedUserPrompts.add(messages.get(messages.size() - 1).content());
                int n = callSeq.getAndIncrement();
                if (n == 0) {
                    // Stage 2: Route ClearContextTool first, then ChatCli#defaultToolRegistry second
                    return new ChatTurnResult("""
                            {
                              "clarifyingQuestion": "",
                              "orderedFiles": [
                                {
                                  "filePath": "src/main/java/com/ecco/tools/ClearContextTool.java",
                                  "anchorSymbol": "ClearContextTool",
                                  "changeSummary": "Create ClearContextTool implementing Tool to clear contextBuffer"
                                },
                                {
                                  "filePath": "src/main/java/com/ecco/ChatCli.java",
                                  "anchorSymbol": "defaultToolRegistry",
                                  "changeSummary": "Register ClearContextTool in defaultToolRegistry"
                                }
                              ]
                            }
                            """, List.of(), new ChatMetrics(320, 95, 120_000_000L, 1_100_000_000L, 0L));
                }
                if (n == 1) {
                    // Deliberate missing closing brace on 1st attempt to verify <10ms JavacTask auto-heal!
                    return new ChatTurnResult("""
                            {
                              "operation": "NEW_FILE",
                              "importsToAdd": ["java.util.Map"],
                              "javaCode": "public final class ClearContextTool implements Tool { private final StringBuilder buf; public ClearContextTool(StringBuilder buf) { this.buf = buf; } @Override public String name() { return \\"clear\\"; } @Override public String execute(Map<String, String> args) { buf.setLength(0); return \\"Cleared\\"; }"
                            }
                            """, List.of(), ChatMetrics.empty());
                }
                if (n == 2) {
                    // Syntax auto-heal retry succeeds
                    return new ChatTurnResult("""
                            {
                              "operation": "NEW_FILE",
                              "importsToAdd": ["java.util.Map"],
                              "javaCode": "public final class ClearContextTool implements Tool {\\n    private final StringBuilder buf;\\n    public ClearContextTool(StringBuilder buf) { this.buf = buf; }\\n    @Override public String name() { return \\"clear\\"; }\\n    @Override public String execute(Map<String, String> args) { buf.setLength(0); return \\"Cleared\\"; }\\n}"
                            }
                            """, List.of(), ChatMetrics.empty());
                }
                // Step 2: ChatCli#defaultToolRegistry receives ClearContextTool(StringBuilder) signature from Step 1!
                return new ChatTurnResult("""
                        {
                          "operation": "REPLACE_SYMBOL",
                          "targetSymbol": "defaultToolRegistry",
                          "importsToAdd": ["com.ecco.tools.ClearContextTool"],
                          "javaCode": "public ToolRegistry defaultToolRegistry() {\\n    ToolRegistry reg = new ToolRegistry();\\n    reg.register(new ClearContextTool(contextBuffer));\\n    return reg;\\n}"
                        }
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
        registry.register(editTool);
        registry.register(buildTestTool);

        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);
        DualModelOrchestrator orchestrator = new DualModelOrchestrator(
                fakeLiquidClient, ctx, registry, editTool, buildTestTool, printer);

        String out = orchestrator.runCodeTask(
                "Add a clear tool that clears contextBuffer and register it in ChatCli",
                ModelPreset.LIQUID.modelId(),
                ModelPreset.LIQUID.modelId(),
                false,
                CancellationToken.none());

        Path createdTool = toolsDir.resolve("ClearContextTool.java");
        assertTrue(Files.isRegularFile(createdTool));
        String toolSrc = Files.readString(createdTool);
        assertTrue(toolSrc.startsWith("package com.ecco.tools;"));
        assertTrue(toolSrc.contains("implements Tool"));

        String updatedCli = Files.readString(cliFile);
        assertTrue(updatedCli.contains("import com.ecco.tools.ClearContextTool;"));
        assertTrue(updatedCli.contains("reg.register(new ClearContextTool(contextBuffer));"));

        // Verify Step 2's prompt received the newly created ClearContextTool constructor signature from Step 1
        String step2Prompt = capturedUserPrompts.get(3);
        assertTrue(step2Prompt.contains("ClearContextTool(StringBuilder"), step2Prompt);
        assertTrue(out.contains("PASSED (exit 0)"));
        assertFalse(out.contains("FAILED"));
    }

    @Test
    void stageFourRepairsExactEnclosingAstMethodOnCompilerError(@TempDir Path root) throws IOException {
        Path mainDir = root.resolve("src/main/java/com/ecco");
        Files.createDirectories(mainDir);
        Path cliFile = mainDir.resolve("ChatCli.java");
        Files.writeString(cliFile, """
                package com.ecco;
                public class ChatCli {
                    public String clearContext() {
                        return "old";
                    }
                }
                """);

        Files.writeString(root.resolve("pom.xml"), "<project><artifactId>ecco</artifactId></project>\n");
        Path marker = root.resolve(".first_run_failed");
        Path mvnw = root.resolve("mvnw");
        // Fail on 1st mvnw run with javac error at ChatCli.java:[4,16], succeed on 2nd run!
        Files.writeString(mvnw, "#!/bin/sh\n"
                + "if [ ! -f \"" + marker.toAbsolutePath() + "\" ]; then\n"
                + "  touch \"" + marker.toAbsolutePath() + "\"\n"
                + "  echo \"[ERROR] " + cliFile.toRealPath() + ":[4,16] cannot find symbol: variable wrongVar\"\n"
                + "  exit 1\n"
                + "fi\n"
                + "echo \"BUILD SUCCESS\"\n");
        Files.setPosixFilePermissions(mvnw, PosixFilePermissions.fromString("rwxr-xr-x"));

        AtomicInteger seq = new AtomicInteger();
        List<String> prompts = new ArrayList<>();
        ModelClient fakeClient = new ModelClient() {
            @Override public String providerName() { return "ollama"; }
            @Override public String endpoint() { return "http://localhost:11434"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("lfm3"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }
            @Override public ChatTurnResult chatWithTools(
                    String m, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                return new ChatTurnResult("", List.of(), ChatMetrics.empty());
            }

            @Override
            public ChatTurnResult chatStructured(
                    String modelName,
                    List<ChatMessage> messages,
                    JsonObject jsonSchema,
                    int maxOutputTokens,
                    InferenceObserver observer,
                    CancellationToken cancellationToken) {
                prompts.add(messages.get(messages.size() - 1).content());
                int n = seq.getAndIncrement();
                if (n == 0) {
                    return new ChatTurnResult("""
                            {"orderedFiles":[{"filePath":"src/main/java/com/ecco/ChatCli.java","anchorSymbol":"clearContext","changeSummary":"Update clearContext"}]}
                            """, List.of(), ChatMetrics.empty());
                }
                if (n == 1) {
                    return new ChatTurnResult("""
                            {"operation":"REPLACE_SYMBOL","targetSymbol":"clearContext","importsToAdd":[],"javaCode":"public String clearContext() {\\n    return wrongVar;\\n}"}
                            """, List.of(), ChatMetrics.empty());
                }
                return new ChatTurnResult("""
                        {"operation":"REPLACE_SYMBOL","targetSymbol":"clearContext","importsToAdd":[],"javaCode":"public String clearContext() {\\n    return \\"Context cleared.\\";\\n}"}
                        """, List.of(), ChatMetrics.empty());
            }
        };

        JavaLanguagePack pack = new JavaLanguagePack();
        WorkspaceGuard guard = new WorkspaceGuard(root);
        UndoHistory undo = new UndoHistory();
        SessionContext ctx = new SessionContext(guard, pack, undo);
        ApprovalPrompt alwaysApprove = (title, details, warn) -> true;
        EditFileTool editTool = new EditFileTool(guard, undo, alwaysApprove, false);
        RunBuildTestTool buildTestTool = new RunBuildTestTool(guard, pack, alwaysApprove);
        ToolRegistry registry = new ToolRegistry();
        registry.register(editTool);
        registry.register(buildTestTool);

        DualModelOrchestrator orchestrator = new DualModelOrchestrator(
                fakeClient, ctx, registry, editTool, buildTestTool,
                new TerminalPrinter(new PrintWriter(new StringWriter()), false));

        String result = orchestrator.runCodeTask(
                "Update clearContext message",
                ModelPreset.LIQUID.modelId(),
                ModelPreset.LIQUID.modelId(),
                false,
                CancellationToken.none());

        assertTrue(Files.readString(cliFile).contains("return \"Context cleared.\";"));
        assertTrue(prompts.get(2).contains("Anchor Symbol: clearContext"), prompts.get(2));
        assertTrue(prompts.get(2).contains("cannot find symbol"), prompts.get(2));
        assertTrue(result.contains("PASSED (exit 0)"));
    }

    @Test
    void bm25SliceNeverEmptiesWhenTopRankedClassExceedsTotalBudget(@TempDir Path root) throws IOException {
        Path mainDir = root.resolve("src/main/java/com/ecco");
        Files.createDirectories(mainDir);
        StringBuilder hugeCli = new StringBuilder("package com.ecco;\npublic class ChatCli {\n");
        for (int i = 0; i < 65; i++) {
            hugeCli.append("    public String handleSessionCommand").append(i)
                    .append("(String inputArg, int count) { return inputArg; }\n");
        }
        hugeCli.append("}\n");
        Files.writeString(mainDir.resolve("ChatCli.java"), hugeCli.toString());
        Files.writeString(mainDir.resolve("SessionMemory.java"), """
                package com.ecco;
                public class SessionMemory {
                    public void clear() {}
                }
                """);

        JavaLanguagePack pack = new JavaLanguagePack();
        String slice = pack.buildBm25RepoSlice(root, "clear session context in ChatCli", 9, 1800);
        assertFalse(slice.isBlank(), "BM25 slice must never be empty when #1 hit is a huge class");
        assertTrue(slice.contains("ChatCli.java"), slice);
        assertTrue(slice.contains("SessionMemory.java"), slice);
    }
}
