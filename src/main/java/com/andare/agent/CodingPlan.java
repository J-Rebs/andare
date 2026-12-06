package com.andare.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured handoff plan produced by the Planner model (Ministral) for the
 * Coder model (Codestral / JetBrains Mellum).
 */
public record CodingPlan(
        String goal,
        List<String> targetFiles,
        List<String> relevantSymbols,
        List<String> steps,
        String verifyTarget,
        String rawPlanText) {

    private static final Pattern FILE_PATH_PATTERN =
            Pattern.compile("([A-Za-z0-9_./-]+\\.(?:java|xml|gradle|kts|properties|yaml|yml|md|txt))");
    private static final Pattern SYMBOL_PATTERN =
            Pattern.compile("\\b((?:[a-z_][a-z0-9_]*\\.)*[A-Z][A-Za-z0-9_]*(?:#[a-zA-Z0-9_]+)?)\\b");

    public CodingPlan {
        goal = goal == null ? "" : goal;
        targetFiles = targetFiles == null ? List.of() : List.copyOf(targetFiles);
        relevantSymbols = relevantSymbols == null ? List.of() : List.copyOf(relevantSymbols);
        steps = steps == null ? List.of() : List.copyOf(steps);
        verifyTarget = verifyTarget == null ? "" : verifyTarget;
        rawPlanText = rawPlanText == null ? "" : rawPlanText;
    }

    public static CodingPlan parseFromModelReply(String task, String rawReply) {
        if (rawReply == null || rawReply.isBlank()) {
            return new CodingPlan(task, List.of(), List.of(), List.of(), "", "");
        }
        List<String> files = new ArrayList<>();
        List<String> symbols = new ArrayList<>();
        List<String> steps = new ArrayList<>();
        String verify = "";

        String[] lines = rawReply.replace("\r\n", "\n").split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String lower = trimmed.toLowerCase();
            if (lower.startsWith("verify:") || lower.startsWith("test:")) {
                verify = trimmed.substring(trimmed.indexOf(':') + 1).trim();
            } else if (lower.startsWith("files:") || lower.startsWith("target files:")) {
                extractMatches(FILE_PATH_PATTERN, trimmed, files);
                extractMatches(SYMBOL_PATTERN, trimmed, symbols);
            } else if (lower.startsWith("symbols:")) {
                extractMatches(SYMBOL_PATTERN, trimmed, symbols);
            } else if (trimmed.matches("^\\d+[.)]\\s+.*") || trimmed.startsWith("- ")) {
                steps.add(trimmed);
                extractMatches(FILE_PATH_PATTERN, trimmed, files);
                extractQualifiedOrMemberSymbols(trimmed, symbols);
            } else {
                extractMatches(FILE_PATH_PATTERN, trimmed, files);
            }
        }
        return new CodingPlan(task, files, symbols, steps, verify, rawReply.trim());
    }

    public String toCoderBrief() {
        StringBuilder sb = new StringBuilder();
        sb.append("Task Goal: ").append(goal).append('\n');
        if (!targetFiles.isEmpty()) {
            sb.append("Target Files: ").append(String.join(", ", targetFiles)).append('\n');
        }
        if (!relevantSymbols.isEmpty()) {
            sb.append("Relevant Symbols: ").append(String.join(", ", relevantSymbols)).append('\n');
        }
        if (!steps.isEmpty()) {
            sb.append("Plan Steps:\n");
            for (String step : steps) {
                sb.append("  ").append(step).append('\n');
            }
        } else if (!rawPlanText.isBlank()) {
            sb.append("Planner Notes:\n").append(rawPlanText).append('\n');
        }
        if (!verifyTarget.isBlank()) {
            sb.append("Verification Target: ").append(verifyTarget).append('\n');
        }
        return sb.toString().trim();
    }

    private static void extractQualifiedOrMemberSymbols(String text, List<String> dest) {
        Matcher m = SYMBOL_PATTERN.matcher(text);
        while (m.find()) {
            String val = m.group(1);
            if ((val.contains(".") || val.contains("#")) && !dest.contains(val)) {
                dest.add(val);
            }
        }
    }

    private static void extractMatches(Pattern pattern, String text, List<String> dest) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            String val = m.group(1);
            if (!dest.contains(val)) {
                dest.add(val);
            }
        }
    }
}
