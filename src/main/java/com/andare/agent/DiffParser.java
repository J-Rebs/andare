package com.andare.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Parses structured edit and new-file blocks emitted by the Coder model:
 *
 * <pre>
 * &lt;&lt;&lt;EDIT path/to/File.java
 * &lt;&lt;&lt;SEARCH
 * old lines
 * ===
 * new lines
 * &gt;&gt;&gt;REPLACE
 * &gt;&gt;&gt;END
 * </pre>
 *
 * and:
 *
 * <pre>
 * &lt;&lt;&lt;NEW_FILE path/to/NewFile.java
 * full file contents
 * &gt;&gt;&gt;END
 * </pre>
 */
public final class DiffParser {

    public record ProposedEdit(String path, String search, String replace, boolean newFile) {}

    private static final Pattern CLOSED_THINK_BLOCK =
            Pattern.compile("(?is)\\[THINK].*?\\[/THINK]|<think>.*?</think>");
    private static final Pattern UNCLOSED_THINK_BLOCK =
            Pattern.compile("(?is)(?:\\[THINK]|<think>).*$");

    private DiffParser() {}

    /**
     * Strips reasoning model scratchpads ({@code [THINK]...[/THINK]} and
     * {@code <think>...</think>}) so draft code inside inner monologues is never
     * parsed as a live workspace edit.
     */
    public static String stripThinkingBlocks(String modelOutput) {
        if (modelOutput == null || modelOutput.isEmpty()) {
            return "";
        }
        String withoutClosed = CLOSED_THINK_BLOCK.matcher(modelOutput).replaceAll("");
        return UNCLOSED_THINK_BLOCK.matcher(withoutClosed).replaceAll("");
    }

    public static List<ProposedEdit> parse(String modelOutput) {
        if (modelOutput == null || modelOutput.isBlank()) {
            return List.of();
        }
        String cleaned = stripThinkingBlocks(modelOutput);
        if (cleaned.isBlank()) {
            return List.of();
        }
        String[] lines = cleaned.replace("\r\n", "\n").split("\n", -1);
        List<ProposedEdit> edits = new ArrayList<>();

        int i = 0;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("<<<EDIT ")) {
                String path = cleanPath(trimmed.substring("<<<EDIT ".length()));
                i++;
                StringBuilder search = new StringBuilder();
                StringBuilder replace = new StringBuilder();
                boolean inSearch = false;
                boolean inReplace = false;
                boolean seenReplaceEnd = false;
                boolean completed = false;

                while (i < lines.length) {
                    String cur = lines[i];
                    String curTrim = cur.trim();
                    if ("<<<SEARCH".equals(curTrim)) {
                        inSearch = true;
                        inReplace = false;
                    } else if (("===".equals(curTrim) || ">>>".equals(curTrim) || "-------".equals(curTrim)) && inSearch) {
                        inSearch = false;
                        inReplace = true;
                    } else if (">>>REPLACE".equals(curTrim)) {
                        inReplace = false;
                        seenReplaceEnd = true;
                    } else if (">>>END".equals(curTrim)) {
                        completed = true;
                        i++;
                        break;
                    } else if (inSearch) {
                        appendLine(search, cur);
                    } else if (inReplace) {
                        appendLine(replace, cur);
                    }
                    i++;
                }
                if ((completed || seenReplaceEnd) && !path.isEmpty() && search.length() > 0) {
                    edits.add(new ProposedEdit(path, search.toString(), replace.toString(), false));
                }
            } else if (trimmed.startsWith("<<<NEW_FILE ")) {
                String path = cleanPath(trimmed.substring("<<<NEW_FILE ".length()));
                i++;
                StringBuilder content = new StringBuilder();
                boolean completed = false;
                while (i < lines.length) {
                    String cur = lines[i];
                    if (">>>END".equals(cur.trim())) {
                        completed = true;
                        i++;
                        break;
                    }
                    appendLine(content, cur);
                    i++;
                }
                if (completed && !path.isEmpty()) {
                    String body = content.toString();
                    if (!body.endsWith("\n")) {
                        body += "\n";
                    }
                    edits.add(new ProposedEdit(path, "", body, true));
                }
            } else {
                i++;
            }
        }
        return edits;
    }

    private static void appendLine(StringBuilder sb, String line) {
        if (sb.length() > 0) {
            sb.append('\n');
        }
        sb.append(line);
    }

    private static String cleanPath(String raw) {
        String p = raw.trim();
        if (p.startsWith("`") && p.endsWith("`") && p.length() >= 2) {
            p = p.substring(1, p.length() - 1).trim();
        }
        return p;
    }
}
