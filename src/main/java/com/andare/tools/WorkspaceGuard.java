package com.andare.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Enforces workspace containment so file reads and edits can never escape the
 * active project root via {@code ..} traversal or symlinks.
 */
public final class WorkspaceGuard {

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "target", "build", ".gradle", "node_modules", ".idea", ".vscode", ".andare");

    private final Path workspaceRoot;

    public WorkspaceGuard(Path workspaceRoot) {
        Path normalized = workspaceRoot.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            try {
                normalized = normalized.toRealPath();
            } catch (IOException ignored) {
                // Keep normalized path if realpath is unavailable.
            }
        }
        this.workspaceRoot = normalized;
    }

    public Path root() {
        return workspaceRoot;
    }

    /**
     * Resolves an existing or new file path strictly within {@link #workspaceRoot}.
     */
    public Path resolveInside(String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IOException("Path must not be blank.");
        }
        Path candidate = Path.of(rawPath.trim());
        Path resolved = candidate.isAbsolute()
                ? candidate.toAbsolutePath().normalize()
                : workspaceRoot.resolve(candidate).normalize();

        if (!resolved.startsWith(workspaceRoot)) {
            throw new IOException("Access denied: path '" + rawPath + "' escapes workspace root " + workspaceRoot);
        }

        if (Files.exists(resolved)) {
            Path real = resolved.toRealPath();
            if (!real.startsWith(workspaceRoot)) {
                throw new IOException("Access denied: symlink '" + rawPath + "' resolves outside workspace root.");
            }
            return real;
        }

        // For non-existent files, verify the nearest existing ancestor is inside workspaceRoot.
        Path ancestor = resolved.getParent();
        while (ancestor != null && !Files.exists(ancestor)) {
            ancestor = ancestor.getParent();
        }
        if (ancestor != null) {
            Path realAncestor = ancestor.toRealPath();
            if (!realAncestor.startsWith(workspaceRoot)) {
                throw new IOException("Access denied: parent path resolves outside workspace root.");
            }
        }
        return resolved;
    }

    /**
     * Resolves a path inside the workspace, falling back to unique filename match
     * when a bare filename or partial path is supplied.
     */
    public Path resolveExistingWithFuzzyMatch(String rawPath) throws IOException {
        List<Path> matches = findExistingMatches(rawPath);
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.size() > 1) {
            StringBuilder sb = new StringBuilder("Ambiguous file '").append(rawPath).append("'; matches:\n");
            for (Path m : matches) {
                sb.append("  - ").append(workspaceRoot.relativize(m)).append('\n');
            }
            throw new IOException(sb.toString().trim());
        }
        throw new IOException("File not found in workspace: " + rawPath);
    }

    /**
     * Finds existing files inside the workspace matching {@code rawPath} directly,
     * by relative suffix (e.g. {@code com/acme/Foo.java} -> {@code src/main/java/com/acme/Foo.java}),
     * or by filename.
     */
    public List<Path> findExistingMatches(String rawPath) throws IOException {
        String cleanedRaw = stripSymbolAnchor(rawPath);
        Path direct = resolveInside(cleanedRaw);
        if (Files.exists(direct)) {
            return List.of(direct);
        }
        String normRaw = cleanedRaw.replace('\\', '/');
        String javaSlashAlt = toJavaSlashCandidate(normRaw);
        String effectiveTarget = !javaSlashAlt.isEmpty() ? javaSlashAlt : normRaw;
        String fileName = Path.of(effectiveTarget).getFileName().toString();
        List<Path> suffixMatches = new ArrayList<>();
        List<Path> nameMatches = new ArrayList<>();
        try (var stream = Files.walk(workspaceRoot, 12)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> !isInsideIgnoredDir(workspaceRoot.relativize(p)))
                    .forEach(p -> {
                        String rel = workspaceRoot.relativize(p).toString().replace('\\', '/');
                        if (rel.equals(normRaw) || rel.endsWith("/" + normRaw)
                                || (!javaSlashAlt.isEmpty()
                                        && (rel.equals(javaSlashAlt) || rel.endsWith("/" + javaSlashAlt)))) {
                            if (suffixMatches.size() < 6) {
                                suffixMatches.add(p);
                            }
                        } else if (p.getFileName().toString().equals(fileName) && nameMatches.size() < 6) {
                            nameMatches.add(p);
                        }
                    });
        }
        return !suffixMatches.isEmpty() ? suffixMatches : nameMatches;
    }

    private static String stripSymbolAnchor(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String trimmed = rawPath.trim();
        int hash = trimmed.indexOf('#');
        return hash > 0 ? trimmed.substring(0, hash).trim() : trimmed;
    }

    private static String toJavaSlashCandidate(String normRaw) {
        if (normRaw.contains("/") || !normRaw.contains(".")) {
            return "";
        }
        String lower = normRaw.toLowerCase();
        for (String ext : List.of(".xml", ".gradle", ".kts", ".md", ".properties", ".yml", ".yaml", ".txt", ".json")) {
            if (lower.endsWith(ext)) {
                return "";
            }
        }
        if (lower.endsWith(".java")) {
            String withoutExt = normRaw.substring(0, normRaw.length() - 5);
            if (withoutExt.contains(".")) {
                return withoutExt.replace('.', '/') + ".java";
            }
            return "";
        }
        return normRaw.replace('.', '/') + ".java";
    }

    public String relativize(Path path) {
        Path abs = path.toAbsolutePath().normalize();
        if (abs.startsWith(workspaceRoot)) {
            String rel = workspaceRoot.relativize(abs).toString();
            return rel.isEmpty() ? "." : rel;
        }
        return path.toString();
    }

    public static boolean isInsideIgnoredDir(Path relativePath) {
        for (Path part : relativePath) {
            String name = part.toString();
            if (IGNORED_DIRS.contains(name)) {
                return true;
            }
        }
        return false;
    }
}
