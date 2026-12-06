package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pure-Java workspace code search ({@code file:line: excerpt}).
 */
public final class SearchCodeTool implements Tool {

    private static final int MAX_HITS = 30;
    private static final long MAX_FILE_BYTES = 512L * 1024L;

    private final WorkspaceGuard guard;

    public SearchCodeTool(WorkspaceGuard guard) {
        this.guard = guard;
    }

    @Override
    public String name() {
        return "search_code";
    }

    @Override
    public String description() {
        return "Search workspace source/config files for a text substring or regex (returns file:line: excerpt).";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only inside workspace; skips binaries/target/.git; max " + MAX_HITS + " hits.";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "query", "Substring or regex to search for",
                        "regex", "Optional 'true' to treat query as regex (default 'false')"),
                List.of("query"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String q = arguments == null ? "" : arguments.getOrDefault("query", "");
        return "Search workspace for '" + q + "'";
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String query = arguments == null ? "" : arguments.getOrDefault("query", "");
        if (query.isBlank()) {
            throw new IOException("Parameter 'query' must not be blank.");
        }
        boolean useRegex = arguments != null && "true".equalsIgnoreCase(arguments.getOrDefault("regex", "false"));
        Pattern regex = null;
        if (useRegex) {
            try {
                regex = Pattern.compile(query);
            } catch (PatternSyntaxException e) {
                throw new IOException("Invalid regex: " + e.getMessage());
            }
        }
        String lowerQuery = query.toLowerCase();

        StringBuilder sb = new StringBuilder();
        int hits = 0;

        try (var stream = Files.walk(guard.root(), 12)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> !WorkspaceGuard.isInsideIgnoredDir(guard.root().relativize(p)))
                    .sorted()
                    .toList();

            for (Path file : files) {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(file);
                if (isBinary(bytes)) {
                    continue;
                }
                String content = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
                String[] lines = content.split("\n", -1);
                String rel = guard.relativize(file);
                for (int i = 0; i < lines.length; i++) {
                    String line = lines[i];
                    boolean matched = regex != null
                            ? regex.matcher(line).find()
                            : line.toLowerCase().contains(lowerQuery);
                    if (matched) {
                        String trimmed = line.trim();
                        if (trimmed.length() > 160) {
                            trimmed = trimmed.substring(0, 157) + "...";
                        }
                        sb.append(rel).append(':').append(i + 1).append(": ").append(trimmed).append('\n');
                        hits++;
                        if (hits >= MAX_HITS) {
                            sb.append("... (hit limit ").append(MAX_HITS).append(" reached)\n");
                            return sb.toString();
                        }
                    }
                }
            }
        }
        return hits == 0 ? "No matches found for: " + query : sb.toString();
    }

    private static boolean isBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, 512);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }
}
