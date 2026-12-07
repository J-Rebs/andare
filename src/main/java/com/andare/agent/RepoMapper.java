package com.andare.agent;

import com.andare.lang.LanguagePack;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/**
 * Stage 1 of Andare's 3-stage coding pipeline: deterministic, zero-LLM-token
 * ultra-dense AST repo map builder and disk cache under {@code ~/.andare/maps/}.
 *
 * <p>Delegates AST parsing and centrality ranking to {@link LanguagePack#buildDenseRepoMap}
 * (JDK 21 {@code JavacTask} + {@code TreeScanner} for Java, with incremental mtime caching),
 * persisting the latest map to {@code ~/.andare/maps/} without touching target git repos.
 */
public final class RepoMapper {

    /** ~1,000–1,200 tokens (~4 chars/token) so the whole repo map fits cleanly inside a 4K–8K KV cache. */
    public static final int DEFAULT_MAX_CHARS = 4400;

    private final Path mapsDir;

    public RepoMapper() {
        this(Path.of(System.getProperty("user.home"), ".andare", "maps"));
    }

    public RepoMapper(Path mapsDir) {
        this.mapsDir = mapsDir;
    }

    public Path mapFileFor(Path projectRoot) {
        Path norm = projectRoot.toAbsolutePath().normalize();
        String baseName = norm.getFileName() != null ? norm.getFileName().toString() : "project";
        String safeName = baseName.replaceAll("[^a-zA-Z0-9._-]", "_");
        return mapsDir.resolve(safeName + "-" + shortHash(norm.toString()) + ".md");
    }

    public Optional<String> loadCached(Path projectRoot) {
        Path file = mapFileFor(projectRoot);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8).trim();
            return content.isEmpty() ? Optional.empty() : Optional.of(content);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Builds (incrementally via mtime cache inside {@link LanguagePack}) the deterministic
     * ultra-dense AST repo map in 0 LLM tokens and persists it under {@code ~/.andare/maps/}.
     */
    public String buildAndCache(
            WorkspaceGuard guard,
            LanguagePack languagePack,
            TerminalPrinter printer,
            int maxChars) throws IOException {
        long startNs = System.nanoTime();
        String denseMap = languagePack.buildDenseRepoMap(guard.root(), maxChars);
        long elapsedMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);

        Files.createDirectories(mapsDir);
        Files.writeString(mapFileFor(guard.root()), denseMap + "\n", StandardCharsets.UTF_8);

        if (printer != null) {
            int estTokens = Math.max(1, denseMap.length() / 4);
            printer.info("AST repo map ready in " + elapsedMs + " ms (~" + estTokens + " tok, 0 LLM tokens).");
        }
        return denseMap;
    }

    public String buildAndCache(
            WorkspaceGuard guard,
            LanguagePack languagePack,
            TerminalPrinter printer) throws IOException {
        return buildAndCache(guard, languagePack, printer, DEFAULT_MAX_CHARS);
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
