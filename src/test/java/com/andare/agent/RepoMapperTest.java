package com.andare.agent;

import com.andare.lang.java.JavaAstRepoMapper;
import com.andare.lang.java.JavaLanguagePack;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepoMapperTest {

    @Test
    void extractsDenseAstStripsGettersAndRanksHubClassesFirst(@TempDir Path root) throws IOException {
        Path project = root.resolve("project");
        Path mapsDir = root.resolve("maps");
        Path pkg = project.resolve("src/main/java/com/acme");
        Files.createDirectories(pkg);

        // Hub interface referenced by both Service and App
        Files.writeString(pkg.resolve("Tool.java"), """
                package com.acme;
                public interface Tool {
                    String name();
                    String execute(String arg);
                }
                """);

        // Implementation referencing Tool + containing a trivial getter that should be stripped
        Files.writeString(pkg.resolve("ClearTool.java"), """
                package com.acme;
                import java.util.List;
                public class ClearTool implements Tool {
                    private String label;
                    public ClearTool(String label) { this.label = label; }
                    public String getLabel() { return label; }
                    public void setLabel(String label) { this.label = label; }
                    @Override public String name() { return "clear"; }
                    @Override public String execute(String arg) { return "cleared " + arg; }
                    @Override public String toString() { return label; }
                }
                """);

        // Entrypoint referencing both Tool and ClearTool
        Files.writeString(pkg.resolve("App.java"), """
                package com.acme;
                public class App {
                    private final Tool tool = new ClearTool("reset");
                    public void run() { tool.execute("all"); }
                }
                """);

        JavaAstRepoMapper astMapper = new JavaAstRepoMapper();
        String dense = astMapper.buildDenseMap(project, 4400);

        // Compression: no package/import lines, no trivial getLabel/setLabel/toString
        assertFalse(dense.contains("package com.acme"));
        assertFalse(dense.contains("import java.util.List"));
        assertFalse(dense.contains("getLabel("));
        assertFalse(dense.contains("setLabel("));
        assertFalse(dense.contains("toString("));

        // Preserves signatures, implements clause, @Override, and calls: edges
        assertTrue(dense.contains("interface Tool"));
        assertTrue(dense.contains("class ClearTool implements Tool"));
        assertTrue(dense.contains("@Override execute(String arg) -> String"));
        assertTrue(dense.contains("calls:"));
        assertTrue(dense.contains("Tool.execute"));

        // Hub ranking: Tool (used_by: 2) appears before App (used_by: 0)
        assertTrue(dense.contains("Tool.java [used_by: 2]"));
        assertTrue(dense.indexOf("Tool.java") < dense.indexOf("App.java"));

        // RepoMapper persists under mapsDir with 0 LLM calls
        RepoMapper repoMapper = new RepoMapper(mapsDir);
        WorkspaceGuard guard = new WorkspaceGuard(project);
        TerminalPrinter printer = new TerminalPrinter(new PrintWriter(new StringWriter()), false);
        String saved = repoMapper.buildAndCache(guard, new JavaLanguagePack(), printer);
        assertTrue(Files.isRegularFile(repoMapper.mapFileFor(guard.root())));
        assertTrue(saved.contains("Tool.java"));
    }
}
