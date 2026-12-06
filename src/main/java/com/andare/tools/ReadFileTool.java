package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Reads a line-numbered UTF-8 slice of a file inside the active workspace.
 */
public final class ReadFileTool implements Tool {

    private static final int MAX_CHARS = 3500;
    private static final int DEFAULT_WINDOW = 120;

    private final WorkspaceGuard guard;

    public ReadFileTool(WorkspaceGuard guard) {
        this.guard = guard;
    }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "Read a UTF-8 file (or line range start_line..end_line) from the workspace with line numbers.";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only inside workspace root; skips binaries; capped at " + MAX_CHARS + " chars per call.";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "path", "Relative path or unique filename inside the project",
                        "start_line", "Optional 1-based start line (default 1)",
                        "end_line", "Optional 1-based end line (default start_line + 119)"),
                List.of("path"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String path = arguments == null ? "" : arguments.getOrDefault("path", arguments.getOrDefault("file", ""));
        return "Read file " + path;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String rawPath = arguments == null ? "" : arguments.getOrDefault("path", arguments.getOrDefault("file", "")).trim();
        Path file = guard.resolveExistingWithFuzzyMatch(rawPath);
        byte[] bytes = Files.readAllBytes(file);
        if (looksBinary(bytes)) {
            throw new IOException("Cannot read binary file: " + guard.relativize(file));
        }

        String text = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
        String[] lines = text.split("\n", -1);
        int start = parseLine(arguments == null ? null : arguments.get("start_line"), 1);
        int end = parseLine(arguments == null ? null : arguments.get("end_line"), start + DEFAULT_WINDOW - 1);
        start = Math.max(1, Math.min(start, lines.length));
        end = Math.max(start, Math.min(end, lines.length));

        StringBuilder sb = new StringBuilder();
        sb.append("File: ").append(guard.relativize(file))
                .append(" (L").append(start).append("-").append(end)
                .append(" of ").append(lines.length).append(" lines)\n");
        for (int ln = start; ln <= end; ln++) {
            String row = String.format("%4d | %s\n", ln, lines[ln - 1]);
            if (sb.length() + row.length() > MAX_CHARS) {
                sb.append("... (truncated at ").append(MAX_CHARS)
                        .append(" chars; pass start_line=").append(ln).append(" to read further)\n");
                break;
            }
            sb.append(row);
        }
        return sb.toString();
    }

    private static int parseLine(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean looksBinary(byte[] bytes) {
        int check = Math.min(bytes.length, 512);
        for (int i = 0; i < check; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }
}
