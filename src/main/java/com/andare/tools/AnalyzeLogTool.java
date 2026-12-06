package com.andare.tools;

import com.andare.lang.LanguagePack;
import com.andare.lang.LogIssue;
import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads a log file and parses stack traces, compiler errors, test failures,
 * and warnings via the active {@link LanguagePack}, resolving frames back to
 * workspace source files.
 */
public final class AnalyzeLogTool implements Tool {

    private static final int DEFAULT_TAIL_LINES = 600;
    private static final int MAX_OUTPUT_CHARS = 4000;

    private final WorkspaceGuard guard;
    private final LanguagePack languagePack;

    public AnalyzeLogTool(WorkspaceGuard guard, LanguagePack languagePack) {
        this.guard = guard;
        this.languagePack = languagePack;
    }

    @Override
    public String name() {
        return "analyze_log";
    }

    @Override
    public String description() {
        return "Parse a log file (or tail N lines) for Java stack traces, compiler/test errors, and resolve frames to project files.";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only log parser inside workspace (default tail " + DEFAULT_TAIL_LINES + " lines; capped at " + MAX_OUTPUT_CHARS + " chars).";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "path", "Path to the log file inside the workspace",
                        "tail_lines", "Optional number of trailing lines to inspect (default 600)",
                        "severity", "Optional filter: ERROR or WARN"),
                List.of("path"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String path = arguments == null ? "" : arguments.getOrDefault("path", "");
        return "Analyze log file " + path;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String rawPath = arguments == null ? "" : arguments.getOrDefault("path", "").trim();
        Path file = guard.resolveExistingWithFuzzyMatch(rawPath);
        int tailLines = DEFAULT_TAIL_LINES;
        if (arguments != null && arguments.containsKey("tail_lines")) {
            try {
                tailLines = Math.max(20, Math.min(5000, Integer.parseInt(arguments.get("tail_lines").trim())));
            } catch (NumberFormatException ignored) {
                // Keep default tail size.
            }
        }
        String severityFilter = arguments == null ? "" : arguments.getOrDefault("severity", "").trim().toUpperCase();

        List<String> allLines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int fromIdx = Math.max(0, allLines.size() - tailLines);
        String tailText = String.join("\n", allLines.subList(fromIdx, allLines.size()));

        List<LogIssue> issues = languagePack.parseLog(tailText, guard.root());
        if (!severityFilter.isEmpty()) {
            List<LogIssue> filtered = new ArrayList<>();
            for (LogIssue issue : issues) {
                if (issue.severity().equalsIgnoreCase(severityFilter)) {
                    filtered.add(issue);
                }
            }
            issues = filtered;
        }
        return "Log: " + guard.relativize(file) + " (scanned last " + (allLines.size() - fromIdx) + " of "
                + allLines.size() + " lines)\n"
                + LogIssue.formatIssues(issues, guard.root(), MAX_OUTPUT_CHARS);
    }
}
