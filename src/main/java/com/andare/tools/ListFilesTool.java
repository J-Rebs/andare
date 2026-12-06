package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Lists relative file paths inside the workspace so the model can see exact
 * package directories and decide where to edit or place new files.
 */
public final class ListFilesTool implements Tool {

    private static final int MAX_FILES = 80;

    private final WorkspaceGuard guard;

    public ListFilesTool(WorkspaceGuard guard) {
        this.guard = guard;
    }

    @Override
    public String name() {
        return "list_files";
    }

    @Override
    public String description() {
        return "List relative file paths in the project (or a subdirectory) to locate files or see where new files belong.";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only inside workspace; skips .git, target, build, node_modules; max " + MAX_FILES + " paths.";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "dir", "Optional relative directory (default '.')",
                        "pattern", "Optional filename substring filter (e.g. '.java' or 'Tool')"),
                List.of());
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String dir = arguments == null ? "." : arguments.getOrDefault("dir", ".");
        return "List files in " + dir;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String dirArg = arguments == null ? "." : arguments.getOrDefault("dir", ".").trim();
        String pattern = arguments == null ? "" : arguments.getOrDefault("pattern", "").trim().toLowerCase();
        Path startDir = dirArg.isEmpty() || ".".equals(dirArg)
                ? guard.root()
                : guard.resolveInside(dirArg);
        if (!Files.isDirectory(startDir)) {
            throw new IOException("Not a directory: " + dirArg);
        }

        List<String> paths = new ArrayList<>();
        try (var stream = Files.walk(startDir, 10)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> !WorkspaceGuard.isInsideIgnoredDir(guard.root().relativize(p)))
                    .sorted()
                    .forEach(p -> {
                        if (paths.size() >= MAX_FILES) {
                            return;
                        }
                        String rel = guard.relativize(p).replace('\\', '/');
                        if (pattern.isEmpty() || rel.toLowerCase().contains(pattern)) {
                            paths.add(rel);
                        }
                    });
        }
        if (paths.isEmpty()) {
            return "No matching files found under " + dirArg;
        }
        StringBuilder sb = new StringBuilder();
        for (String p : paths) {
            sb.append(p).append('\n');
        }
        if (paths.size() >= MAX_FILES) {
            sb.append("... (showing first ").append(MAX_FILES).append(" files; pass 'dir' or 'pattern' to narrow)\n");
        }
        return sb.toString().trim();
    }
}
