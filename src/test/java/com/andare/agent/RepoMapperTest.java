package com.andare.agent;

import com.andare.lang.ProjectStructure;
import com.andare.lang.java.JavaLanguagePack;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.ModelClient;
import com.andare.model.ToolDefinition;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepoMapperTest {

    @Test
    void buildsCachesAndRefreshesRepoMapUnderMapsDir(@TempDir Path root) throws IOException {
        Path project = root.resolve("project");
        Path mapsDir = root.resolve("maps");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(project.resolve("pom.xml"), "<project><artifactId>demo</artifactId></project>");
        Files.writeString(pkg.resolve("Main.java"), "package com.acme;\npublic class Main { public static void main(String[] a) {} }\n");

        AtomicInteger calls = new AtomicInteger(0);
        ModelClient fakeClient = new ModelClient() {
            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("liquid"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }
            @Override public ChatTurnResult chatWithTools(
                    String m, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                int n = calls.incrementAndGet();
                return new ChatTurnResult("## Entrypoints\nMain.java (v" + n + ")", List.of(), ChatMetrics.empty());
            }
        };

        WorkspaceGuard guard = new WorkspaceGuard(project);
        ProjectStructure structure = new JavaLanguagePack().analyzeProject(project);
        RepoMapper mapper = new RepoMapper(mapsDir);
        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);

        String first = mapper.getOrBuild(guard, structure, fakeClient, "liquid", printer, false, CancellationToken.none());
        assertTrue(first.contains("Main.java (v1)"));
        assertEquals(1, calls.get());

        // Cached hit does not call model again
        String second = mapper.getOrBuild(guard, structure, fakeClient, "liquid", printer, false, CancellationToken.none());
        assertEquals(first, second);
        assertEquals(1, calls.get());

        // Force refresh rebuilds
        String third = mapper.getOrBuild(guard, structure, fakeClient, "liquid", printer, true, CancellationToken.none());
        assertTrue(third.contains("Main.java (v2)"));
        assertEquals(2, calls.get());
    }
}
