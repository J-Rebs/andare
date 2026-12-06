package com.andare;

import com.andare.lang.LanguageRegistry;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatMetrics;
import com.andare.model.ChatTurnResult;
import com.andare.model.ModelClient;
import com.andare.model.ToolDefinition;
import com.andare.model.profile.HardwareProfile;
import com.andare.runtime.LocalRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AndareCliTest {

    @Test
    void rejectsApiKeysInCliFlags() {
        HardwareProfile hw = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        assertThrows(IllegalArgumentException.class,
                () -> CliConfig.parse(new String[]{"--api-key", "secret"}, Map.of(), hw));
    }

    @Test
    void runsOfflineStructureAndLogAndInteractiveCommands(@TempDir Path root) throws IOException {
        Path pkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(root.resolve("pom.xml"), "<project><artifactId>demo</artifactId></project>");
        Files.writeString(pkg.resolve("Main.java"), """
                package com.acme;
                public class Main {
                    public static void main(String[] args) {
                        System.out.println("ok");
                    }
                }
                """);
        Files.writeString(root.resolve("err.log"), """
                java.lang.IllegalArgumentException: bad arg
                \tat com.acme.Main.main(Main.java:4)
                """);

        HardwareProfile hw = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        ModelClient fakeClient = fakeClient();

        // 1. Offline --structure
        StringWriter structOut = new StringWriter();
        CliConfig structCfg = CliConfig.parse(
                new String[]{"--project", root.toString(), "--structure", "--no-color"}, Map.of(), hw);
        int code1 = new AndareCli(structCfg, hw, fakeClient, LocalRuntime.NOOP,
                new LanguageRegistry(false), new BufferedReader(new StringReader("")), new PrintWriter(structOut))
                .run("");
        assertEquals(0, code1);
        assertTrue(structOut.toString().contains("Maven"));
        assertTrue(structOut.toString().contains("com.acme.Main"));

        // 2. One-shot --explain
        StringWriter explainOut = new StringWriter();
        CliConfig explainCfg = CliConfig.parse(
                new String[]{"--project", root.toString(), "--explain", "Main", "--no-color"}, Map.of(), hw);
        int code2 = new AndareCli(explainCfg, hw, fakeClient, LocalRuntime.NOOP,
                new LanguageRegistry(false), new BufferedReader(new StringReader("")), new PrintWriter(explainOut))
                .run("");
        assertEquals(0, code2);
        assertTrue(explainOut.toString().contains("Explained Main"));

        // 3. Interactive REPL commands (/structure, /log, /coder mellum, /helper, /exit)
        String replInput = "/structure\n/log err.log\n/coder mellum\n/helper on\n/exit\n";
        StringWriter replOut = new StringWriter();
        CliConfig replCfg = CliConfig.parse(
                new String[]{"--project", root.toString(), "--no-color"}, Map.of(), hw);
        int code3 = new AndareCli(replCfg, hw, fakeClient, LocalRuntime.NOOP,
                new LanguageRegistry(false), new BufferedReader(new StringReader(replInput)), new PrintWriter(replOut))
                .run("");
        assertEquals(0, code3);
        String outText = replOut.toString();
        assertTrue(outText.contains("IllegalArgumentException"));
        assertTrue(outText.contains("Mellum2.1"));
        assertTrue(outText.contains("Helper mode ON"));
    }

    private static ModelClient fakeClient() {
        return new ModelClient() {
            @Override public String providerName() { return "fake"; }
            @Override public String endpoint() { return "http://localhost"; }
            @Override public String connectionHint() { return ""; }
            @Override public boolean supportsPull() { return false; }
            @Override public boolean isServerReachable() { return true; }
            @Override public List<String> listModels() { return List.of("ministral"); }
            @Override public boolean isModelAvailable(String m) { return true; }
            @Override public void pullModel(String m, Consumer<PullProgress> c) {}
            @Override public String chat(String m, List<ChatMessage> msgs, Consumer<String> tc) { return ""; }
            @Override public ChatTurnResult chatWithTools(
                    String m, List<ChatMessage> msgs, List<ToolDefinition> defs,
                    Consumer<String> tc, CancellationToken tok) {
                return new ChatTurnResult("Explained Main cleanly.", List.of(), ChatMetrics.empty());
            }
        };
    }
}
