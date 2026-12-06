package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registry of local tools, supporting strict read-only filtering for Helper Mode.
 */
public final class ToolRegistry {

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public void register(Tool tool) {
        tools.put(tool.name(), tool);
    }

    public Optional<Tool> find(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(tools.get(name.trim()));
    }

    public List<Tool> all() {
        return List.copyOf(tools.values());
    }

    public List<ToolDefinition> definitions(boolean includeWriteAndExec) {
        List<ToolDefinition> defs = new ArrayList<>();
        for (Tool tool : tools.values()) {
            if (includeWriteAndExec || !tool.isWriteOrExec()) {
                defs.add(tool.definition());
            }
        }
        return defs;
    }
}
