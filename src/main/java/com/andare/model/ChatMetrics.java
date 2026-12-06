package com.andare.model;

/**
 * Runtime timing and token telemetry reported by a local model backend.
 */
public record ChatMetrics(
        int promptTokens,
        int outputTokens,
        long promptEvalDurationNs,
        long evalDurationNs,
        long loadDurationNs) {

    public static ChatMetrics empty() {
        return new ChatMetrics(0, 0, 0L, 0L, 0L);
    }

    public boolean hasData() {
        return promptTokens > 0 || outputTokens > 0 || evalDurationNs > 0;
    }

    public double outputTokensPerSecond() {
        if (outputTokens <= 0 || evalDurationNs <= 0) {
            return 0.0;
        }
        return outputTokens / (evalDurationNs / 1_000_000_000.0);
    }

    public double loadSeconds() {
        return Math.max(0.0, loadDurationNs / 1_000_000_000.0);
    }

    public double evalSeconds() {
        return Math.max(0.0, evalDurationNs / 1_000_000_000.0);
    }
}
