package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.io.IOException;
import java.util.Map;

/**
 * A bounded local capability exposed to Andare's Planner / Coder models.
 */
public interface Tool {

    String name();

    String description();

    String scopeAndLimits();

    ToolDefinition definition();

    default boolean isWriteOrExec() {
        return false;
    }

    default boolean requiresApproval() {
        return isWriteOrExec();
    }

    default String safetyWarning(Map<String, String> arguments) {
        return "";
    }

    String describeAction(Map<String, String> arguments);

    String execute(Map<String, String> arguments) throws IOException;
}
