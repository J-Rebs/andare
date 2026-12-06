package com.andare.agent;

import com.andare.lang.ProjectStructure;
import com.andare.lang.SourceSymbol;
import com.andare.model.CancellationToken;
import com.andare.model.ChatMessage;
import com.andare.model.ChatTurnResult;
import com.andare.model.ModelClient;
import com.andare.tools.ReadFileTool;
import com.andare.tools.WorkspaceGuard;
import com.andare.ui.TerminalPrinter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Builds and caches an abbreviated AI architectural map of a repository under
 * {@code ~/.andare/maps/} (keeping target repositories clean of untracked files).
 *
 * <p>Designed so a fast local model like Liquid ({@code LFM2.5-1.2B}) can distill
 * the project's entrypoints, key interfaces, state owners, and package layout once,
 * giving the Coder model ({@code Ministral 3B}) accurate architectural grounding.
 */
public final class RepoMapper {

    private static final int MAX_MAP_CHARS = 2400;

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

    public String getOrBuild(
            WorkspaceGuard guard,
            ProjectStructure structure,
            ModelClient client,
            String mapperModel,
            TerminalPrinter printer,
            boolean forceRefresh,
            CancellationToken token) throws IOException {
        if (!forceRefresh) {
            Optional<String> cached = loadCached(guard.root());
            if (cached.isPresent()) {
                return cached.get();
            }
        }

        printer.phaseBanner("MAP", mapperModel);
        String rawSeed = buildSeedPacket(guard, structure);
        List<ChatMessage> messages = List.of(
                ChatMessage.of(ChatMessage.Role.SYSTEM, """
                        You are building a concise, factual architectural cheat-sheet of a Java project
                        for a coding assistant. Be strictly grounded in the provided structure and files.
                        Output <= 350 words using these exact 4 headings:
                        ## Entrypoints & State Owners
                        (Which classes own main/CLI loop, session memory, registries, config)
                        ## Key Interfaces & Contracts
                        (Exact interface/base class names and required methods to implement)
                        ## Package Layout (Where Files Go)
                        (Exact src/main/java/... and src/test/java/... directories and their roles)
                        ## Build & Test Conventions
                        """),
                ChatMessage.of(ChatMessage.Role.USER, rawSeed));

        ChatTurnResult result = client.withReplyBudget(900)
                .chatWithTools(mapperModel, messages, List.of(), piece -> {}, token);
        String mapText = result.content().trim();
        if (mapText.isEmpty()) {
            mapText = structure.toCompactSummary(MAX_MAP_CHARS);
        } else if (mapText.length() > MAX_MAP_CHARS) {
            mapText = mapText.substring(0, MAX_MAP_CHARS) + "\n...(truncated)";
        }

        Files.createDirectories(mapsDir);
        Files.writeString(mapFileFor(guard.root()), mapText + "\n", StandardCharsets.UTF_8);
        printer.info("Saved repo map to " + mapFileFor(guard.root()));
        return mapText;
    }

    private static String buildSeedPacket(WorkspaceGuard guard, ProjectStructure structure) {
        StringBuilder sb = new StringBuilder();
        sb.append(structure.toCompactSummary(2200)).append("\n\n");

        // Sample headers (lines 1-50) of entrypoints + key interfaces/registries so the map is factual.
        Set<Path> keyFiles = new LinkedHashSet<>();
        for (List<SourceSymbol> syms : structure.typesByPackage().values()) {
            for (SourceSymbol sym : syms) {
                if (sym.file() == null || !sym.parentType().isEmpty()) {
                    continue;
                }
                String rel = guard.relativize(sym.file()).replace('\\', '/');
                if (rel.contains("/test/") || rel.startsWith("src/test/")) {
                    continue;
                }
                if ("interface".equals(sym.kind())
                        || structure.entrypoints().contains(sym.qualifiedName())
                        || sym.name().endsWith("Registry")
                        || sym.name().endsWith("Cli")
                        || sym.name().endsWith("Manager")) {
                    keyFiles.add(sym.file());
                }
                if (keyFiles.size() >= 6) {
                    break;
                }
            }
            if (keyFiles.size() >= 6) {
                break;
            }
        }

        ReadFileTool rf = new ReadFileTool(guard);
        for (Path file : keyFiles) {
            if (sb.length() > 5500) {
                break;
            }
            try {
                String slice = rf.execute(Map.of(
                        "path", guard.relativize(file),
                        "start_line", "1",
                        "end_line", "50"));
                sb.append(slice).append("\n---\n");
            } catch (IOException ignored) {
                // Skip unreadable files.
            }
        }
        return sb.toString();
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
