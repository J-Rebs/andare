package com.andare.agent;

/**
 * Operating mode for an Andare session or command.
 */
public enum AgentMode {
    CODE("code", "Plan with Planner, then generate & verify [y/N]-approved edits with Coder"),
    PLAN("plan", "Explore codebase/logs and design a coding plan without editing files"),
    HELPER("helper", "Read-only mentor mode explaining classes, methods, and concepts so you can code yourself");

    private final String flagName;
    private final String summary;

    AgentMode(String flagName, String summary) {
        this.flagName = flagName;
        this.summary = summary;
    }

    public String flagName() {
        return flagName;
    }

    public String summary() {
        return summary;
    }

    public static AgentMode fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return CODE;
        }
        String norm = raw.trim().toLowerCase();
        for (AgentMode mode : values()) {
            if (mode.flagName.equals(norm)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown mode '" + raw + "' (expected: code, plan, helper)");
    }
}
