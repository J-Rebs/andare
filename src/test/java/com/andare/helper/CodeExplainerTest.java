package com.andare.helper;

import com.andare.agent.SessionContext;
import com.andare.lang.java.JavaLanguagePack;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.ModelClient;
import com.andare.model.ToolDefinition;
import com.andare.tools.ApprovalPrompt;
import com.andare.tools.EditFileTool;
import com.andare.tools.ReadFileTool;
import com.andare.tools.ReadSymbolTool;
import com.andare.tools.SearchCodeTool;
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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodeExplainerTest {

    @Test
    void assemblesGroundedStudyPacketAndExcludesWriteTools(@TempDir Path root) throws IOException {
        Path mainPkg = root.resolve("src/main/java/com/acme");
        Path testPkg = root.resolve("src/test/java/com/acme");
        Files.createDirectories(mainPkg);
        Files.createDirectories(testPkg);
        Files.writeString(mainPkg.resolve("TaxService.java"), """
                package com.acme;
                import java.math.BigDecimal;
                public class TaxService {
                    public BigDecimal compute(BigDecimal amount) {
                        return amount.multiply(new BigDecimal("0.08"));
                    }
                }
                """);
        Files.writeString(mainPkg.resolve("Checkout.java"), """
                package com.acme;
                import java.math.BigDecimal;
                public class Checkout {
                    private final TaxService taxService = new TaxService();
                    public BigDecimal total(BigDecimal sub) {
                        return sub.add(taxService.compute(sub));
                    }
                }
                """);
        Files.writeString(testPkg.resolve("TaxServiceTest.java"), "package com.acme;\nclass TaxServiceTest {}\n");

        WorkspaceGuard guard = new WorkspaceGuard(root);
        JavaLanguagePack java = new JavaLanguagePack();
        UndoHistory undo = new UndoHistory();
        SessionContext ctx = new SessionContext(guard, java, undo);

        ApprovalPrompt neverPrompt = (t, d, w) -> false;
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(guard));
        registry.register(new ReadSymbolTool(guard, java));
        registry.register(new SearchCodeTool(guard));
        registry.register(new EditFileTool(guard, undo, neverPrompt, false));

        List<ToolDefinition> capturedTools = new ArrayList<>();
        List<ChatMessage> capturedMessages = new ArrayList<>();

        ModelClient fakeClient = new ModelClient() {
            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("ministral"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }

            @Override
            public ChatTurnResult chatWithTools(
                    String m, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                capturedMessages.addAll(msgs);
                capturedTools.addAll(defs);
                return new ChatTurnResult("## 1. Role & Collaborators\nExplained!", List.of(), ChatMetrics.empty());
            }
        };

        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);
        CodeExplainer explainer = new CodeExplainer(fakeClient, ctx, registry, printer);
        String reply = explainer.explain("TaxService#compute", "ministral", CancellationToken.none());

        assertTrue(reply.contains("Role & Collaborators"));
        assertFalse(capturedTools.stream().anyMatch(d -> "edit_file".equals(d.name())));
        String userPacket = capturedMessages.get(capturedMessages.size() - 1).content();
        assertTrue(userPacket.contains("amount.multiply"));
        assertTrue(userPacket.contains("TaxServiceTest.java"));
        assertTrue(userPacket.contains("Checkout.java"));
    }

    @Test
    void explainsWholeRepoUsingAstMapAndPromptingGuide(@TempDir Path root) throws IOException {
        Path mainPkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(mainPkg);
        Files.writeString(mainPkg.resolve("ChatCli.java"), """
                package com.acme;
                public class ChatCli {
                    public void handleCommand(String cmd) {}
                }
                """);

        WorkspaceGuard guard = new WorkspaceGuard(root);
        JavaLanguagePack java = new JavaLanguagePack();
        SessionContext ctx = new SessionContext(guard, java, new UndoHistory());
        ToolRegistry registry = new ToolRegistry();
        List<ChatMessage> captured = new ArrayList<>();

        ModelClient fakeClient = new ModelClient() {
            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("ministral"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }

            @Override
            public ChatTurnResult chatWithTools(
                    String m, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                captured.addAll(msgs);
                return new ChatTurnResult("## Architecture\nUse ChatCli#handleCommand.", List.of(), ChatMetrics.empty());
            }
        };

        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);
        CodeExplainer explainer = new CodeExplainer(fakeClient, ctx, registry, printer);
        String reply = explainer.explain("", "ministral", CancellationToken.none());

        assertTrue(reply.contains("ChatCli#handleCommand"));
        assertTrue(captured.get(0).content().contains("Prompting Cheat-Sheet"));
        String userPacket = captured.get(captured.size() - 1).content();
        assertTrue(userPacket.contains("Deterministic AST Repo Map"));
        assertTrue(userPacket.contains("handleCommand(String cmd) -> void"));
    }
}
