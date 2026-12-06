package com.andare.lang;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LanguageRegistryTest {

    @Test
    void detectsJavaAndSupportsCustomLanguagePackRegistration(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("pyproject.toml"), "[project]\nname = \"demo\"\n");
        Files.writeString(root.resolve("app.py"), "def hello():\n    return 'hi'\n");

        LanguageRegistry registry = new LanguageRegistry(false);
        assertTrue(registry.findById("java").isPresent());

        LanguagePack pythonPack = new LanguagePack() {
            @Override public String id() { return "python"; }
            @Override public String displayName() { return "Python"; }
            @Override public Set<String> fileExtensions() { return Set.of(".py"); }
            @Override public boolean detectProject(Path dir) {
                return Files.exists(dir.resolve("pyproject.toml"));
            }
            @Override public ProjectStructure analyzeProject(Path dir) {
                return new ProjectStructure("python", "pip", "3.12", dir,
                        List.of(), List.of(dir), List.of(), List.of(), java.util.Map.of(), List.of(), java.util.Map.of());
            }
            @Override public List<SourceSymbol> parseFile(Path file, String content) { return List.of(); }
            @Override public List<LogIssue> parseLog(String logContent, Path projectRoot) { return List.of(); }
            @Override public Optional<List<String>> defaultBuildCommand(Path dir) { return Optional.empty(); }
            @Override public Optional<List<String>> defaultTestCommand(Path dir, String target) {
                return Optional.of(List.of("pytest"));
            }
        };

        registry.register(pythonPack);
        assertEquals("python", registry.detectForWorkspace(root).orElseThrow().id());
        assertEquals("python", registry.findForFile(Path.of("app.py")).orElseThrow().id());
    }
}
