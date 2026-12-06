package com.andare.tools;

import com.andare.lang.LanguagePack;
import com.andare.lang.ProjectStructure;
import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Read-only structural analysis tool backed by the active {@link LanguagePack}.
 */
public final class ProjectStructureTool implements Tool {

    private final WorkspaceGuard guard;
    private final LanguagePack languagePack;

    public ProjectStructureTool(WorkspaceGuard guard, LanguagePack languagePack) {
        this.guard = guard;
        this.languagePack = languagePack;
    }

    @Override
    public String name() {
        return "project_structure";
    }

    @Override
    public String description() {
        return "Inspect the project's build system, modules, dependencies, packages, classes, entrypoints, and test pairings.";
    }

    @Override
    public String scopeAndLimits() {
        return "Read-only structural map via " + languagePack.displayName() + " (max 500 source files; capped at 3,500 chars).";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of("max_chars", "Optional character budget (default 3500)"),
                List.of());
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        return "Analyze " + languagePack.displayName() + " project structure at " + guard.root();
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        int maxChars = 3500;
        if (arguments != null && arguments.containsKey("max_chars")) {
            try {
                maxChars = Math.max(500, Math.min(12000, Integer.parseInt(arguments.get("max_chars").trim())));
            } catch (NumberFormatException ignored) {
                // Keep default budget.
            }
        }
        ProjectStructure structure = languagePack.analyzeProject(guard.root());
        return structure.toCompactSummary(maxChars);
    }
}
