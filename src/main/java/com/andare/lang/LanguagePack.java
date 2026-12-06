package com.andare.lang;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Extension point for language-specific project structure analysis, symbol parsing,
 * log/stack-trace analysis, and build/test execution.
 *
 * <p>Additional languages can implement this interface and register via
 * {@link LanguageRegistry#register(LanguagePack)} or {@link java.util.ServiceLoader}.
 */
public interface LanguagePack {

    String id();

    String displayName();

    Set<String> fileExtensions();

    boolean detectProject(Path root);

    ProjectStructure analyzeProject(Path root) throws IOException;

    List<SourceSymbol> parseFile(Path file, String content);

    List<LogIssue> parseLog(String logContent, Path projectRoot);

    Optional<List<String>> defaultBuildCommand(Path root);

    Optional<List<String>> defaultTestCommand(Path root, String targetTest);
}
