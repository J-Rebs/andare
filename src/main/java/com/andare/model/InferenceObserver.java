package com.andare.model;

/**
 * Callback hook for observing real-time local model inference stages.
 */
public interface InferenceObserver {

    InferenceObserver NOOP = new InferenceObserver() {};

    default void onSendingPayload(int bytes, int messageCount, int toolCount) {}

    default void onProcessingPrompt(boolean warmInMemory) {}

    default void onModelLoaded() {}

    default void onReplyChunk(String chunk) {}

    default void onToolCallRequested(String toolName) {}
}
