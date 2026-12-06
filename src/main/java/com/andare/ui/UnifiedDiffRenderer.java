package com.andare.ui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java LCS line diff producing unified diff hunks ({@code @@ -a,b +c,d @@})
 * with optional ANSI syntax coloring.
 */
public final class UnifiedDiffRenderer {

    private static final String RESET = "\u001B[0m";
    private static final String RED = "\u001B[31m";
    private static final String GREEN = "\u001B[32m";
    private static final String CYAN = "\u001B[36m";
    private static final String BOLD = "\u001B[1m";

    private UnifiedDiffRenderer() {}

    public static String render(String displayPath, String oldText, String newText, boolean color) {
        return render(displayPath, oldText, newText, 3, color);
    }

    public static String render(
            String displayPath,
            String oldText,
            String newText,
            int contextLines,
            boolean color) {
        List<String> oldLines = splitLines(oldText);
        List<String> newLines = splitLines(newText);
        List<DiffOp> ops = computeOps(oldLines, newLines);

        boolean anyChange = false;
        for (DiffOp op : ops) {
            if (op.type != OpType.EQUAL) {
                anyChange = true;
                break;
            }
        }
        if (!anyChange) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        appendLine(sb, "--- a/" + displayPath, color ? BOLD : "");
        appendLine(sb, "+++ b/" + displayPath, color ? BOLD : "");

        List<Hunk> hunks = groupHunks(ops, Math.max(0, contextLines));
        for (Hunk hunk : hunks) {
            String header = String.format(
                    "@@ -%d,%d +%d,%d @@",
                    hunk.oldStart, hunk.oldCount, hunk.newStart, hunk.newCount);
            appendLine(sb, header, color ? CYAN : "");
            for (DiffOp op : hunk.ops) {
                switch (op.type) {
                    case EQUAL -> appendLine(sb, " " + op.line, "");
                    case DELETE -> appendLine(sb, "-" + op.line, color ? RED : "");
                    case INSERT -> appendLine(sb, "+" + op.line, color ? GREEN : "");
                }
            }
        }
        return sb.toString();
    }

    private enum OpType {
        EQUAL, DELETE, INSERT
    }

    private record DiffOp(OpType type, String line, int oldLineNo, int newLineNo) {}

    private record Hunk(int oldStart, int oldCount, int newStart, int newCount, List<DiffOp> ops) {}

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        String normalized = text.replace("\r\n", "\n");
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return Arrays.asList(normalized.split("\n", -1));
    }

    private static List<DiffOp> computeOps(List<String> a, List<String> b) {
        int m = a.size();
        int n = b.size();
        // Guard against huge files by trimming common prefix/suffix first.
        int prefix = 0;
        while (prefix < m && prefix < n && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < (m - prefix) && suffix < (n - prefix)
                && a.get(m - 1 - suffix).equals(b.get(n - 1 - suffix))) {
            suffix++;
        }

        List<DiffOp> result = new ArrayList<>();
        for (int i = 0; i < prefix; i++) {
            result.add(new DiffOp(OpType.EQUAL, a.get(i), i + 1, i + 1));
        }

        int midM = m - prefix - suffix;
        int midN = n - prefix - suffix;
        if ((long) midM * midN <= 4_000_000L) {
            int[][] lcs = new int[midM + 1][midN + 1];
            for (int i = midM - 1; i >= 0; i--) {
                for (int j = midN - 1; j >= 0; j--) {
                    if (a.get(prefix + i).equals(b.get(prefix + j))) {
                        lcs[i][j] = lcs[i + 1][j + 1] + 1;
                    } else {
                        lcs[i][j] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
                    }
                }
            }
            int i = 0;
            int j = 0;
            while (i < midM && j < midN) {
                if (a.get(prefix + i).equals(b.get(prefix + j))) {
                    result.add(new DiffOp(OpType.EQUAL, a.get(prefix + i), prefix + i + 1, prefix + j + 1));
                    i++;
                    j++;
                } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                    result.add(new DiffOp(OpType.DELETE, a.get(prefix + i), prefix + i + 1, prefix + j + 1));
                    i++;
                } else {
                    result.add(new DiffOp(OpType.INSERT, b.get(prefix + j), prefix + i + 1, prefix + j + 1));
                    j++;
                }
            }
            while (i < midM) {
                result.add(new DiffOp(OpType.DELETE, a.get(prefix + i), prefix + i + 1, prefix + j + 1));
                i++;
            }
            while (j < midN) {
                result.add(new DiffOp(OpType.INSERT, b.get(prefix + j), prefix + i + 1, prefix + j + 1));
                j++;
            }
        } else {
            for (int i = 0; i < midM; i++) {
                result.add(new DiffOp(OpType.DELETE, a.get(prefix + i), prefix + i + 1, prefix + 1));
            }
            for (int j = 0; j < midN; j++) {
                result.add(new DiffOp(OpType.INSERT, b.get(prefix + j), prefix + midM + 1, prefix + j + 1));
            }
        }

        for (int s = 0; s < suffix; s++) {
            int ai = m - suffix + s;
            int bi = n - suffix + s;
            result.add(new DiffOp(OpType.EQUAL, a.get(ai), ai + 1, bi + 1));
        }
        return result;
    }

    private static List<Hunk> groupHunks(List<DiffOp> ops, int context) {
        List<Integer> changeIndices = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).type != OpType.EQUAL) {
                changeIndices.add(i);
            }
        }
        if (changeIndices.isEmpty()) {
            return Collections.emptyList();
        }

        List<Hunk> hunks = new ArrayList<>();
        int start = Math.max(0, changeIndices.get(0) - context);
        int end = Math.min(ops.size() - 1, changeIndices.get(0) + context);

        for (int idx = 1; idx < changeIndices.size(); idx++) {
            int c = changeIndices.get(idx);
            int nextStart = Math.max(0, c - context);
            if (nextStart <= end + 1) {
                end = Math.min(ops.size() - 1, c + context);
            } else {
                hunks.add(buildHunk(ops.subList(start, end + 1)));
                start = nextStart;
                end = Math.min(ops.size() - 1, c + context);
            }
        }
        hunks.add(buildHunk(ops.subList(start, end + 1)));
        return hunks;
    }

    private static Hunk buildHunk(List<DiffOp> slice) {
        int oldStart = slice.get(0).oldLineNo;
        int newStart = slice.get(0).newLineNo;
        int oldCount = 0;
        int newCount = 0;
        for (DiffOp op : slice) {
            if (op.type == OpType.EQUAL || op.type == OpType.DELETE) {
                oldCount++;
            }
            if (op.type == OpType.EQUAL || op.type == OpType.INSERT) {
                newCount++;
            }
        }
        if (oldCount == 0) {
            oldStart = Math.max(0, oldStart - 1);
        }
        if (newCount == 0) {
            newStart = Math.max(0, newStart - 1);
        }
        return new Hunk(oldStart, oldCount, newStart, newCount, slice);
    }

    private static void appendLine(StringBuilder sb, String line, String ansiPrefix) {
        if (ansiPrefix != null && !ansiPrefix.isEmpty()) {
            sb.append(ansiPrefix).append(line).append(RESET).append('\n');
        } else {
            sb.append(line).append('\n');
        }
    }
}
