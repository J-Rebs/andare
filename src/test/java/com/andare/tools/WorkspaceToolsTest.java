package com.andare.tools;

import com.andare.lang.java.JavaLanguagePack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceToolsTest {

    @Test
    void workspaceInspectionToolsWorkEndToEnd(@TempDir Path root) throws IOException {
        Path pkg = root.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);
        Files.writeString(root.resolve("pom.xml"), "<project><artifactId>demo</artifactId></project>");
        Files.writeString(pkg.resolve("Greeter.java"), """
                package com.acme;
                public class Greeter {
                    public String greet(String who) {
                        return "Hello " + who;
                    }
                }
                """);
        Files.writeString(root.resolve("app.log"), """
                2026-12-06 ERROR Boom
                java.lang.IllegalStateException: bad greeting
                \tat com.acme.Greeter.greet(Greeter.java:4)
                """);

        WorkspaceGuard guard = new WorkspaceGuard(root);
        JavaLanguagePack java = new JavaLanguagePack();

        String structure = new ProjectStructureTool(guard, java).execute(Map.of());
        assertTrue(structure.contains("Greeter"));

        String sym = new ReadSymbolTool(guard, java).execute(Map.of("symbol", "Greeter#greet"));
        assertTrue(sym.contains("return \"Hello \" + who;"));

        String slice = new ReadFileTool(guard).execute(Map.of("path", "Greeter.java", "start_line", "1", "end_line", "4"));
        assertTrue(slice.contains("   1 | package com.acme;"));

        String search = new SearchCodeTool(guard).execute(Map.of("query", "Hello"));
        assertTrue(search.contains("Greeter.java:4:"));

        String logOut = new AnalyzeLogTool(guard, java).execute(Map.of("path", "app.log"));
        assertTrue(logOut.contains("IllegalStateException"));
        assertTrue(logOut.contains("Greeter.java:4"));
    }
}
