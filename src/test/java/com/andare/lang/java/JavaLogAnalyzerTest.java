package com.andare.lang.java;

import com.andare.lang.LogIssue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaLogAnalyzerTest {

    private final JavaLogAnalyzer analyzer = new JavaLogAnalyzer();

    @Test
    void parsesStackTraceWithCausedByDeduplicatesAndResolvesWorkspaceFile(@TempDir Path root) throws IOException {
        Path srcDir = root.resolve("src/main/java/com/acme");
        Files.createDirectories(srcDir);
        Path worker = srcDir.resolve("Worker.java");
        Files.writeString(worker, """
                package com.acme;
                public class Worker {
                    public void run() {
                        String x = null;
                        x.trim();
                    }
                }
                """);

        String log = """
                2026-12-06 10:00:01 ERROR Worker failed
                java.lang.RuntimeException: Wrapper failure
                \tat com.acme.Runner.go(Runner.java:12)
                Caused by: java.lang.NullPointerException: Cannot invoke "String.trim()"
                \tat com.acme.Worker.run(Worker.java:5)
                \t... 12 more
                java.lang.RuntimeException: Wrapper failure
                \tat com.acme.Runner.go(Runner.java:12)
                Caused by: java.lang.NullPointerException: Cannot invoke "String.trim()"
                \tat com.acme.Worker.run(Worker.java:5)
                \t... 12 more
                2026-12-06 10:00:02 WARN Cache nearing capacity
                """;

        List<LogIssue> issues = analyzer.parseLog(log, root);
        assertEquals(3, issues.size());
        LogIssue trace = issues.stream().filter(i -> "stack_trace".equals(i.kind())).findFirst().orElseThrow();
        assertEquals(2, trace.occurrences());
        assertTrue(trace.title().contains("NullPointerException"));
        assertNotNull(trace.primarySourceFile());
        assertEquals(5, trace.primaryLine());
        assertTrue(trace.snippet().contains("x.trim();"));

        assertTrue(issues.stream().anyMatch(i -> "WARN".equals(i.severity())
                && i.message().contains("Cache nearing capacity")));
    }

    @Test
    void parsesMavenCompilerErrors(@TempDir Path root) throws IOException {
        Path srcDir = root.resolve("src/main/java/com/acme");
        Files.createDirectories(srcDir);
        Path app = srcDir.resolve("App.java");
        Files.writeString(app, "package com.acme;\npublic class App {\n  int x = bad();\n}\n");

        String mavenOutput = "[ERROR] " + app.toAbsolutePath() + ":[3,11] cannot find symbol\n"
                + "[ERROR]   symbol:   method bad()\n";

        List<LogIssue> issues = analyzer.parseLog(mavenOutput, root);
        assertEquals(1, issues.size());
        LogIssue err = issues.get(0);
        assertEquals("compiler", err.kind());
        assertEquals(3, err.primaryLine());
        assertTrue(err.message().contains("cannot find symbol"));
        assertTrue(err.snippet().contains("bad()"));
    }
}
