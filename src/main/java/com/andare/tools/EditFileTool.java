package com.andare.tools;

import com.andare.model.ToolDefinition;
import com.andare.ui.UnifiedDiffRenderer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Applies search-and-replace or new-file edits strictly within the workspace,
 * previews a unified diff, records an {@link UndoHistory} snapshot, and always
 * requires explicit {@code [y/N]} approval before touching disk.
 */
public final class EditFileTool implements Tool {

    private final WorkspaceGuard guard;
    private final UndoHistory undoHistory;
    private final ApprovalPrompt approvalPrompt;
    private final boolean colorDiff;

    public EditFileTool(
            WorkspaceGuard guard,
            UndoHistory undoHistory,
            ApprovalPrompt approvalPrompt,
            boolean colorDiff) {
        this.guard = guard;
        this.undoHistory = undoHistory;
        this.approvalPrompt = approvalPrompt;
        this.colorDiff = colorDiff;
    }

    @Override
    public String name() {
        return "edit_file";
    }

    @Override
    public String description() {
        return "Edit an existing workspace file via exact search/replace, or create a new file (always previews diff & asks [y/N]).";
    }

    @Override
    public String scopeAndLimits() {
        return "Workspace-contained edits only; requires [y/N] approval per edit; supports /undo.";
    }

    @Override
    public boolean isWriteOrExec() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "path", "Relative path inside the workspace",
                        "search", "Exact existing text to replace (leave empty when creating a new file with mode=new)",
                        "replace", "Replacement text (or full content when mode=new)",
                        "mode", "Optional: 'replace' (default), 'new', or 'overwrite'"),
                List.of("path", "replace"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String path = arguments == null ? "" : arguments.getOrDefault("path", "");
        return "Edit file " + path;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String rawPath = arguments == null ? "" : arguments.getOrDefault("path", "").trim();
        String search = arguments == null ? "" : arguments.getOrDefault("search", "");
        String replace = arguments == null ? "" : arguments.getOrDefault("replace", "");
        String mode = arguments == null ? "replace" : arguments.getOrDefault("mode", "replace").trim();

        Path target = resolveTargetPath(rawPath, mode);
        boolean exists = Files.exists(target);
        String oldContent = exists ? Files.readString(target, StandardCharsets.UTF_8) : "";
        String newContent = computeNewContent(target, exists, oldContent, search, replace, mode);

        if (exists && oldContent.equals(newContent)) {
            return "No changes required for " + guard.relativize(target) + ".";
        }

        String rel = guard.relativize(target);
        String diff = UnifiedDiffRenderer.render(rel, oldContent, newContent, colorDiff);
        String title = (exists ? "Apply edit to " : "Create new file ") + rel;
        if (!approvalPrompt.approve(title, diff, "")) {
            return "Edit declined by user: " + rel;
        }

        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        undoHistory.record(target, exists, oldContent, exists ? "reverted edit" : "removed new file");
        Files.writeString(target, newContent, StandardCharsets.UTF_8);
        return "Applied edit to " + rel + " (" + (exists ? "modified" : "created") + ").";
    }

    public String applyDirect(String rawPath, String search, String replace, boolean isNewFile) throws IOException {
        return execute(Map.of(
                "path", rawPath,
                "search", search == null ? "" : search,
                "replace", replace == null ? "" : replace,
                "mode", isNewFile ? "new" : "replace"));
    }

    /**
     * Previews a unified diff for an AST-spliced full file string, prompts {@code [y/N]},
     * records an {@link UndoHistory} snapshot, and writes inside {@link WorkspaceGuard}.
     */
    public String applyPreparedContent(String rawPath, String preparedFullContent, boolean isNewFile)
            throws IOException {
        return execute(Map.of(
                "path", rawPath,
                "search", "",
                "replace", preparedFullContent == null ? "" : preparedFullContent,
                "mode", isNewFile ? "new" : "overwrite"));
    }

    private Path resolveTargetPath(String rawPath, String mode) throws IOException {
        Path direct = guard.resolveInside(rawPath);
        if ("new".equalsIgnoreCase(mode)) {
            if (!Files.exists(direct) && rawPath.trim().endsWith(".java")) {
                String directRel = guard.relativize(direct).replace('\\', '/');
                if (!directRel.startsWith("src/")) {
                    List<Path> existing = guard.findExistingMatches(rawPath);
                    if (existing.size() == 1) {
                        String existingRel = guard.relativize(existing.get(0)).replace('\\', '/');
                        if (existingRel.startsWith("src/")) {
                            throw new IOException("Refusing to create duplicate file '" + rawPath
                                    + "' outside src/: existing file found at '" + existingRel
                                    + "'. Use <<<EDIT " + existingRel + " instead.");
                        }
                    }
                }
            }
            return direct;
        }
        if (Files.exists(direct)) {
            return direct;
        }
        List<Path> matches = guard.findExistingMatches(rawPath);
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.size() > 1) {
            return guard.resolveExistingWithFuzzyMatch(rawPath);
        }
        return direct;
    }

    public static String computeNewContent(
            Path target,
            boolean exists,
            String oldContent,
            String search,
            String replace,
            String mode) throws IOException {
        if ("new".equalsIgnoreCase(mode) || "overwrite".equalsIgnoreCase(mode)
                || (!exists && (search == null || search.isEmpty()))) {
            return replace;
        }
        if (!exists) {
            throw new IOException("Cannot edit missing file: " + target.getFileName());
        }
        if (search == null || search.isEmpty()) {
            throw new IOException("Search block must not be empty when modifying an existing file: " + target.getFileName());
        }

        String normalizedOld = oldContent.replace("\r\n", "\n");
        String normalizedSearch = search.replace("\r\n", "\n");
        String normalizedReplace = replace.replace("\r\n", "\n");

        int firstIdx = normalizedOld.indexOf(normalizedSearch);
        if (firstIdx >= 0) {
            int secondIdx = normalizedOld.indexOf(normalizedSearch, firstIdx + 1);
            if (secondIdx >= 0) {
                throw new IOException("Ambiguous SEARCH block in " + target.getFileName()
                        + ": matched multiple locations. Include more surrounding lines.");
            }
            return normalizedOld.substring(0, firstIdx)
                    + normalizedReplace
                    + normalizedOld.substring(firstIdx + normalizedSearch.length());
        }

        // Whitespace-tolerant line-by-line fallback (trims trailing spaces per line).
        LineSpan span = findTrimmedLineMatch(normalizedOld, normalizedSearch);
        if (span == null) {
            throw new IOException("SEARCH block did not match " + target.getFileName()
                    + ". Read the file again and quote exact lines.");
        }
        if (span.multiple()) {
            throw new IOException("Ambiguous SEARCH block in " + target.getFileName()
                    + ": matched multiple locations with trimmed whitespace.");
        }
        return normalizedOld.substring(0, span.startOffset())
                + normalizedReplace
                + normalizedOld.substring(span.endOffset());
    }

    private record LineSpan(int startOffset, int endOffset, boolean multiple) {}

    private static LineSpan findTrimmedLineMatch(String text, String search) {
        String[] textLines = text.split("\n", -1);
        String[] searchLines = search.split("\n", -1);
        if (searchLines.length == 0 || textLines.length < searchLines.length) {
            return null;
        }
        int[] lineOffsets = new int[textLines.length];
        int offset = 0;
        for (int i = 0; i < textLines.length; i++) {
            lineOffsets[i] = offset;
            offset += textLines[i].length() + 1;
        }

        int matchLine = -1;
        for (int i = 0; i <= textLines.length - searchLines.length; i++) {
            boolean allEqual = true;
            for (int j = 0; j < searchLines.length; j++) {
                if (!textLines[i + j].trim().equals(searchLines[j].trim())) {
                    allEqual = false;
                    break;
                }
            }
            if (allEqual) {
                if (matchLine >= 0) {
                    return new LineSpan(0, 0, true);
                }
                matchLine = i;
            }
        }
        if (matchLine < 0) {
            return null;
        }
        int startOff = lineOffsets[matchLine];
        int lastLine = matchLine + searchLines.length - 1;
        int endOff = lineOffsets[lastLine] + textLines[lastLine].length();
        return new LineSpan(startOff, endOff, false);
    }
}
