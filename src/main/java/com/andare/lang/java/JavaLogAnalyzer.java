package com.andare.lang.java;

import com.andare.lang.LogIssue;
import com.andare.lang.LogIssue.StackFrame;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses Java runtime logs, multi-line stack traces (with {@code Caused by:}),
 * Maven/{@code javac} compiler errors, JUnit/Surefire test failures, and
 * Logback/Log4j/JUL {@code ERROR}/{@code WARN} lines, resolving frames to workspace files.
 */
public final class JavaLogAnalyzer {

    private static final Pattern STACK_HEADER_PATTERN =
            Pattern.compile("^(?:.*?\\s+)?(?:Exception in thread \"[^\"]+\"\\s+)?([a-zA-Z0-9_.$]+(?:Exception|Error|Throwable))(?::\\s*(.*))?$");
    private static final Pattern CAUSED_BY_PATTERN =
            Pattern.compile("^\\s*Caused by:\\s*([a-zA-Z0-9_.$]+)(?::\\s*(.*))?$");
    private static final Pattern STACK_FRAME_PATTERN =
            Pattern.compile("^\\s*at\\s+([a-zA-Z0-9_.$]+)\\.([a-zA-Z0-9_$<>]+)\\(([^():\\s]+)(?::(\\d+))?\\)\\s*$");
    private static final Pattern MAVEN_JAVAC_ERROR_PATTERN =
            Pattern.compile("^\\[(ERROR|WARNING)]\\s+([^:\\s][^:]*\\.java):\\[(\\d+),(\\d+)]\\s*(.*)$");
    private static final Pattern JAVAC_DIRECT_PATTERN =
            Pattern.compile("^([^:\\s][^:]*\\.java):(\\d+):\\s*(error|warning):\\s*(.*)$");
    private static final Pattern SUREFIRE_FAILURE_PATTERN =
            Pattern.compile("^\\[ERROR]\\s+([A-Za-z0-9_.$]+)\\.([A-Za-z0-9_$]+):(\\d+)\\s*(.*)$");
    private static final Pattern LOG_LEVEL_PATTERN =
            Pattern.compile("^.*\\b(ERROR|SEVERE|WARN|WARNING)\\b[:\\s\\]-]+(.*)$");

    public List<LogIssue> parseLog(String logContent, Path projectRoot) {
        if (logContent == null || logContent.isBlank()) {
            return List.of();
        }
        String[] lines = logContent.replace("\r\n", "\n").split("\n", -1);
        Map<String, MutableIssue> grouped = new LinkedHashMap<>();

        int i = 0;
        while (i < lines.length) {
            String line = lines[i];

            // 1. Maven compiler error: [ERROR] /path/File.java:[line,col] message
            Matcher mvnErr = MAVEN_JAVAC_ERROR_PATTERN.matcher(line);
            if (mvnErr.matches()) {
                String severity = "WARNING".equals(mvnErr.group(1)) ? "WARN" : "ERROR";
                Path resolved = resolveFilePath(projectRoot, mvnErr.group(2));
                int lineNo = parseIntSafe(mvnErr.group(3));
                String msg = mvnErr.group(5).trim();
                StringBuilder extra = new StringBuilder(msg);
                int j = i + 1;
                while (j < lines.length && lines[j].startsWith("[ERROR]   ")) {
                    extra.append(" | ").append(lines[j].substring("[ERROR]".length()).trim());
                    j++;
                }
                addIssue(grouped, "compiler", severity, "Compilation " + severity.toLowerCase(),
                        extra.toString(), List.of(), resolved, lineNo, projectRoot);
                i = j;
                continue;
            }

            // 2. Direct javac error: File.java:42: error: message
            Matcher javacErr = JAVAC_DIRECT_PATTERN.matcher(line);
            if (javacErr.matches()) {
                String severity = "warning".equalsIgnoreCase(javacErr.group(3)) ? "WARN" : "ERROR";
                Path resolved = resolveFilePath(projectRoot, javacErr.group(1));
                int lineNo = parseIntSafe(javacErr.group(2));
                addIssue(grouped, "compiler", severity, "javac " + severity.toLowerCase(),
                        javacErr.group(4).trim(), List.of(), resolved, lineNo, projectRoot);
                i++;
                continue;
            }

            // 3. Surefire JUnit test failure: [ERROR]   FooTest.bar:42 expected...
            Matcher surefire = SUREFIRE_FAILURE_PATTERN.matcher(line);
            if (surefire.matches()) {
                String cls = surefire.group(1);
                String method = surefire.group(2);
                int lineNo = parseIntSafe(surefire.group(3));
                Path resolved = resolveClassToFile(projectRoot, cls, cls + ".java");
                StackFrame frame = new StackFrame(cls, method, cls + ".java", lineNo, resolved);
                addIssue(grouped, "test_failure", "ERROR", cls + "#" + method,
                        surefire.group(4).trim(), List.of(frame), resolved, lineNo, projectRoot);
                i++;
                continue;
            }

            // 4. Stack trace header followed by "at ..." frames (and optional Caused by:)
            if (i + 1 < lines.length && STACK_FRAME_PATTERN.matcher(lines[i + 1]).matches()) {
                Matcher header = STACK_HEADER_PATTERN.matcher(line.trim());
                String title = header.matches() ? header.group(1) : line.trim();
                String message = header.matches() && header.group(2) != null ? header.group(2).trim() : "";

                List<StackFrame> frames = new ArrayList<>();
                int j = i + 1;
                while (j < lines.length) {
                    String cur = lines[j];
                    Matcher fm = STACK_FRAME_PATTERN.matcher(cur);
                    if (fm.matches()) {
                        String cls = fm.group(1);
                        String mth = fm.group(2);
                        String file = fm.group(3);
                        int ln = parseIntSafe(fm.group(4));
                        Path resolved = resolveClassToFile(projectRoot, cls, file);
                        frames.add(new StackFrame(cls, mth, file, ln, resolved));
                        j++;
                        continue;
                    }
                    if (cur.trim().startsWith("... ") && cur.trim().endsWith(" more")) {
                        j++;
                        continue;
                    }
                    Matcher caused = CAUSED_BY_PATTERN.matcher(cur);
                    if (caused.matches()) {
                        title = caused.group(1) + " (root cause of " + shortClass(title) + ")";
                        if (caused.group(2) != null && !caused.group(2).isBlank()) {
                            message = caused.group(2).trim();
                        }
                        frames.clear();
                        j++;
                        continue;
                    }
                    break;
                }
                StackFrame primary = pickPrimaryFrame(frames);
                Path primaryFile = primary != null ? primary.resolvedWorkspaceFile() : null;
                int primaryLine = primary != null ? primary.lineNumber() : 0;
                addIssue(grouped, "stack_trace", "ERROR", title, message, frames, primaryFile, primaryLine, projectRoot);
                i = j;
                continue;
            }

            // 5. Generic ERROR / WARN log line
            Matcher logLine = LOG_LEVEL_PATTERN.matcher(line);
            if (logLine.matches() && !line.contains("[ERROR] -> [Help")) {
                String rawLvl = logLine.group(1);
                String severity = ("WARN".equals(rawLvl) || "WARNING".equals(rawLvl)) ? "WARN" : "ERROR";
                String msg = logLine.group(2).trim();
                if (!msg.isEmpty() && !msg.startsWith("Tests run:") && !msg.startsWith("Re-run Maven")) {
                    addIssue(grouped, "log", severity, severity + " log", msg, List.of(), null, 0, projectRoot);
                }
            }
            i++;
        }

        List<LogIssue> out = new ArrayList<>(grouped.size());
        for (MutableIssue m : grouped.values()) {
            out.add(m.toImmutable());
        }
        return out;
    }

    private static void addIssue(
            Map<String, MutableIssue> grouped,
            String kind,
            String severity,
            String title,
            String message,
            List<StackFrame> frames,
            Path primaryFile,
            int primaryLine,
            Path projectRoot) {
        String topFrameKey = frames.isEmpty()
                ? (primaryFile != null ? primaryFile.getFileName() + ":" + primaryLine : message)
                : frames.get(0).className() + "." + frames.get(0).methodName() + ":" + frames.get(0).lineNumber();
        String key = kind + "|" + severity + "|" + title + "|" + topFrameKey;
        MutableIssue existing = grouped.get(key);
        if (existing != null) {
            existing.occurrences++;
            return;
        }
        String snippet = readSnippet(primaryFile, primaryLine);
        grouped.put(key, new MutableIssue(kind, severity, title, message, frames, primaryFile, primaryLine, snippet));
    }

    private static StackFrame pickPrimaryFrame(List<StackFrame> frames) {
        for (StackFrame f : frames) {
            if (f.resolvedWorkspaceFile() != null) {
                return f;
            }
        }
        return frames.isEmpty() ? null : frames.get(0);
    }

    private static Path resolveFilePath(Path projectRoot, String rawPath) {
        if (projectRoot == null || rawPath == null || rawPath.isBlank()) {
            return null;
        }
        Path p = Path.of(rawPath.trim());
        if (!p.isAbsolute()) {
            p = projectRoot.resolve(p);
        }
        Path norm = p.toAbsolutePath().normalize();
        if (Files.isRegularFile(norm) && norm.startsWith(projectRoot.toAbsolutePath().normalize())) {
            return norm;
        }
        return findFileByName(projectRoot, p.getFileName() != null ? p.getFileName().toString() : rawPath);
    }

    private static Path resolveClassToFile(Path projectRoot, String fqcn, String fileName) {
        if (projectRoot == null) {
            return null;
        }
        String cleanClass = fqcn;
        int dollar = cleanClass.indexOf('$');
        if (dollar >= 0) {
            cleanClass = cleanClass.substring(0, dollar);
        }
        if (cleanClass.contains(".")) {
            String relJava = cleanClass.replace('.', '/') + ".java";
            for (String prefix : List.of("src/main/java/", "src/test/java/", "src/")) {
                Path candidate = projectRoot.resolve(prefix + relJava).normalize();
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        }
        if (fileName != null && !fileName.isBlank() && fileName.endsWith(".java")) {
            return findFileByName(projectRoot, fileName);
        }
        return null;
    }

    private static Path findFileByName(Path root, String fileName) {
        if (root == null || fileName == null || fileName.isBlank() || !Files.isDirectory(root)) {
            return null;
        }
        try (var stream = Files.walk(root, 10)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals(fileName))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private static String readSnippet(Path file, int targetLine) {
        if (file == null || targetLine <= 0 || !Files.isRegularFile(file)) {
            return "";
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int start = Math.max(1, targetLine - 3);
            int end = Math.min(lines.size(), targetLine + 3);
            StringBuilder sb = new StringBuilder();
            for (int ln = start; ln <= end; ln++) {
                String marker = (ln == targetLine) ? " >> " : "    ";
                sb.append(String.format("%4d%s%s", ln, marker, lines.get(ln - 1)));
                if (ln < end) {
                    sb.append('\n');
                }
            }
            return sb.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private static int parseIntSafe(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String shortClass(String fqcn) {
        int dot = fqcn.lastIndexOf('.');
        return dot >= 0 ? fqcn.substring(dot + 1) : fqcn;
    }

    private static final class MutableIssue {
        final String kind;
        final String severity;
        final String title;
        final String message;
        final List<StackFrame> frames;
        final Path primaryFile;
        final int primaryLine;
        final String snippet;
        int occurrences = 1;

        MutableIssue(
                String kind,
                String severity,
                String title,
                String message,
                List<StackFrame> frames,
                Path primaryFile,
                int primaryLine,
                String snippet) {
            this.kind = kind;
            this.severity = severity;
            this.title = title;
            this.message = message;
            this.frames = List.copyOf(frames);
            this.primaryFile = primaryFile;
            this.primaryLine = primaryLine;
            this.snippet = snippet;
        }

        LogIssue toImmutable() {
            return new LogIssue(kind, severity, title, message, occurrences, frames, primaryFile, primaryLine, snippet);
        }
    }
}
