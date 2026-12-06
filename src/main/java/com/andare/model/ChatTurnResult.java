package com.andare.model;

import java.util.List;

/**
 * Complete result of a single model inference turn.
 */
public record ChatTurnResult(String content, List<ToolCall> toolCalls, ChatMetrics metrics) {

    public ChatTurnResult {
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        metrics = metrics == null ? ChatMetrics.empty() : metrics;
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
