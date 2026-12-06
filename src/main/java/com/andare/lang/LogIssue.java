package com.andare.lang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Structured diagnostic parsed from a runtime log, stack trace, compiler output, or test report.
 */
public record LogIssue(
        String kind,
        String severity,
        String title,
        String message,
        int occurrences,
        List<StackFrame> frames,
        Path primarySourceFile,
        int primaryLine,
        String snippet) {

    public record StackFrame(
            String className,
            String methodName,
            String fileName,
            int lineNumber,
            Path resolvedWorkspaceFile) {

        public String formatCompact() {
            String loc = fileName != null && !fileName.isBlank()
                    ? fileName + (lineNumber > 0 ? ":" + lineNumber : "")
                    : "unknown";
            String base = className + "." + methodName + "(" + loc + ")";
            return resolvedWorkspaceFile != null ? base + " [workspace]" : base;
        }
    }

    public LogIssue {
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(severity, "severity must not be null");
        Objects.requireNonNull(title, "title must not be null");
        message = message == null ? "" : message;
        occurrences = Math.max(1, occurrences);
        frames = frames == null ? List.of() : List.copyOf(frames);
        snippet = snippet == null ? "" : snippet;
    }

    public static String formatIssues(List<LogIssue> issues, Path workspaceRoot, int maxChars) {
        if (issues == null || issues.isEmpty()) {
            return "No errors, stack traces, or warnings detected.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Detected ").append(issues.size()).append(" distinct issue(s):\n");
        for (int i = 0; i < issues.size(); i++) {
            LogIssue issue = issues.get(i);
            sb.append(i + 1).append(". [").append(issue.severity()).append(" / ").append(issue.kind()).append("] ")
                    .append(issue.title());
            if (issue.occurrences() > 1) {
                sb.append(" (x").append(issue.occurrences()).append(")");
            }
            sb.append('\n');
            if (!issue.message().isBlank()) {
                sb.append("   Message: ").append(issue.message()).append('\n');
            }
            if (issue.primarySourceFile() != null) {
                String rel = relativize(workspaceRoot, issue.primarySourceFile());
                sb.append("   Source: ").append(rel);
                if (issue.primaryLine() > 0) {
                    sb.append(':').append(issue.primaryLine());
                }
                sb.append('\n');
            }
            if (!issue.frames().isEmpty()) {
                int frameLimit = Math.min(5, issue.frames().size());
                sb.append("   Top frames:\n");
                for (int f = 0; f < frameLimit; f++) {
                    sb.append("     at ").append(issue.frames().get(f).formatCompact()).append('\n');
                }
            }
            if (!issue.snippet().isBlank()) {
                sb.append("   Snippet:\n");
                for (String line : issue.snippet().split("\n")) {
                    sb.append("     ").append(line).append('\n');
                }
            }
            if (maxChars > 0 && sb.length() >= maxChars) {
                sb.append("...(more issues truncated)\n");
                break;
            }
        }
        String result = sb.toString();
        if (maxChars > 0 && result.length() > maxChars) {
            return result.substring(0, Math.max(0, maxChars - 20)) + "\n...(truncated)\n";
        }
        return result;
    }

    private static String relativize(Path root, Path file) {
        if (root == null) {
            return file.toString();
        }
        try {
            return root.toAbsolutePath().normalize().relativize(file.toAbsolutePath().normalize()).toString();
        } catch (IllegalArgumentException e) {
            return file.toString();
        }
    }
}
