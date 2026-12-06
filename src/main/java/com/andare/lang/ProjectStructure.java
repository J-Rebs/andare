package com.andare.lang;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Language-agnostic structural map of a software project.
 */
public record ProjectStructure(
        String languageId,
        String buildSystem,
        String runtimeVersion,
        Path root,
        List<String> modules,
        List<Path> sourceRoots,
        List<Path> testRoots,
        List<String> dependencies,
        Map<String, List<SourceSymbol>> typesByPackage,
        List<String> entrypoints,
        Map<String, String> testPairings) {

    public ProjectStructure {
        Objects.requireNonNull(languageId, "languageId must not be null");
        Objects.requireNonNull(root, "root must not be null");
        buildSystem = buildSystem == null ? "unknown" : buildSystem;
        runtimeVersion = runtimeVersion == null ? "unknown" : runtimeVersion;
        modules = modules == null ? List.of() : List.copyOf(modules);
        sourceRoots = sourceRoots == null ? List.of() : List.copyOf(sourceRoots);
        testRoots = testRoots == null ? List.of() : List.copyOf(testRoots);
        dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        typesByPackage = typesByPackage == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(typesByPackage));
        entrypoints = entrypoints == null ? List.of() : List.copyOf(entrypoints);
        testPairings = testPairings == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(testPairings));
    }

    public int totalTypeCount() {
        int count = 0;
        for (List<SourceSymbol> list : typesByPackage.values()) {
            count += list.size();
        }
        return count;
    }

    /**
     * Formats a concise, token-efficient structural overview suitable for both
     * terminal display and local LLM prompts.
     */
    public String toCompactSummary(int maxChars) {
        StringBuilder sb = new StringBuilder();
        sb.append("Project: ").append(root.getFileName() != null ? root.getFileName() : root).append('\n');
        sb.append("Language: ").append(languageId)
                .append(" | Build: ").append(buildSystem)
                .append(" | Runtime: ").append(runtimeVersion).append('\n');

        if (!modules.isEmpty()) {
            sb.append("Modules (").append(modules.size()).append("): ")
                    .append(String.join(", ", modules.subList(0, Math.min(12, modules.size()))))
                    .append('\n');
        }
        if (!sourceRoots.isEmpty()) {
            sb.append("Source roots: ").append(joinRelativePaths(sourceRoots)).append('\n');
        }
        if (!testRoots.isEmpty()) {
            sb.append("Test roots: ").append(joinRelativePaths(testRoots)).append('\n');
        }
        if (!entrypoints.isEmpty()) {
            sb.append("Entrypoints: ").append(String.join(", ", entrypoints)).append('\n');
        }
        if (!dependencies.isEmpty()) {
            int limit = Math.min(20, dependencies.size());
            sb.append("Dependencies (").append(dependencies.size()).append("): ")
                    .append(String.join(", ", dependencies.subList(0, limit)));
            if (dependencies.size() > limit) {
                sb.append(" ...(+").append(dependencies.size() - limit).append(" more)");
            }
            sb.append('\n');
        }

        sb.append("Packages & Types (").append(typesByPackage.size()).append(" packages, ")
                .append(totalTypeCount()).append(" types):\n");
        for (Map.Entry<String, List<SourceSymbol>> entry : typesByPackage.entrySet()) {
            String pkg = entry.getKey().isEmpty() ? "(default)" : entry.getKey();
            sb.append("  ").append(pkg).append(": ");
            List<SourceSymbol> syms = entry.getValue();
            for (int i = 0; i < syms.size(); i++) {
                SourceSymbol sym = syms.get(i);
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(sym.name()).append(" [").append(sym.kind())
                        .append(" L").append(sym.startLine()).append("-").append(sym.endLine()).append("]");
            }
            sb.append('\n');
            if (maxChars > 0 && sb.length() > maxChars - 300) {
                sb.append("  ... (truncated; use read_symbol or search_code for details)\n");
                break;
            }
        }

        if (!testPairings.isEmpty() && (maxChars <= 0 || sb.length() < maxChars - 180)) {
            sb.append("Test Pairings (").append(testPairings.size()).append("):\n");
            int shown = 0;
            for (Map.Entry<String, String> pair : testPairings.entrySet()) {
                sb.append("  ").append(pair.getKey()).append(" <-> ").append(pair.getValue()).append('\n');
                if (++shown >= 15 || (maxChars > 0 && sb.length() >= maxChars - 80)) {
                    if (testPairings.size() > shown) {
                        sb.append("  ...(+").append(testPairings.size() - shown).append(" more)\n");
                    }
                    break;
                }
            }
        }

        String out = sb.toString();
        if (maxChars > 0 && out.length() > maxChars) {
            return out.substring(0, Math.max(0, maxChars - 20)) + "\n...(truncated)\n";
        }
        return out;
    }

    private String joinRelativePaths(List<Path> paths) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Path p = paths.get(i);
            try {
                Path rel = root.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize());
                sb.append(rel.toString().isEmpty() ? "." : rel.toString());
            } catch (IllegalArgumentException e) {
                sb.append(p.toString());
            }
        }
        return sb.toString();
    }
}
