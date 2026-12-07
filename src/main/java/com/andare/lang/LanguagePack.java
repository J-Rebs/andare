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

    /**
     * Builds a deterministic, token-dense structural repo map (0 LLM tokens)
     * ranked by architectural centrality for local LLM prompts.
     */
    default String buildDenseRepoMap(Path root, int maxChars) throws IOException {
        return analyzeProject(root).toCompactSummary(maxChars);
    }

    /**
     * Builds a BM25-filtered context slice (~300–450 tokens) of the top {@code topK}
     * classes most relevant to {@code query} so compact local models stay focused.
     */
    default String buildBm25RepoSlice(Path root, String query, int topK, int maxChars) throws IOException {
        return buildDenseRepoMap(root, maxChars);
    }

    List<SourceSymbol> parseFile(Path file, String content);

    List<LogIssue> parseLog(String logContent, Path projectRoot);

    Optional<List<String>> defaultBuildCommand(Path root);

    Optional<List<String>> defaultTestCommand(Path root, String targetTest);
}
