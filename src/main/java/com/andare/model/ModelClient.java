package com.andare.model;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/**
 * Abstraction over a 100% local LLM runtime (Ollama or local OpenAI-compatible server).
 * Zero API keys are ever required or accepted.
 */
public interface ModelClient {

    record PullProgress(String status, long completed, long total) {
        public int percent() {
            if (total <= 0) {
                return -1;
            }
            return (int) Math.min(100, (completed * 100) / total);
        }
    }

    String providerName();

    String endpoint();

    String connectionHint();

    boolean supportsPull();

    boolean isServerReachable();

    List<String> listModels() throws IOException;

    boolean isModelAvailable(String modelName) throws IOException;

    void pullModel(String modelName, Consumer<PullProgress> progressConsumer) throws IOException;

    String chat(String modelName, List<ChatMessage> messages, Consumer<String> tokenConsumer) throws IOException;

    default String chat(
            String modelName,
            List<ChatMessage> messages,
            Consumer<String> tokenConsumer,
            CancellationToken cancellationToken) throws IOException {
        return chat(modelName, messages, tokenConsumer);
    }

    default ChatTurnResult chatWithTools(
            String modelName,
            List<ChatMessage> messages,
            List<ToolDefinition> tools,
            Consumer<String> tokenConsumer,
            CancellationToken cancellationToken) throws IOException {
        String text = chat(modelName, messages, tokenConsumer, cancellationToken);
        return new ChatTurnResult(text, List.of(), ChatMetrics.empty());
    }

    default ChatTurnResult chatWithTools(
            String modelName,
            List<ChatMessage> messages,
            List<ToolDefinition> tools,
            Consumer<String> tokenConsumer,
            InferenceObserver observer,
            CancellationToken cancellationToken) throws IOException {
        InferenceObserver obs = observer == null ? InferenceObserver.NOOP : observer;
        obs.onSendingPayload(0, messages == null ? 0 : messages.size(), tools == null ? 0 : tools.size());
        obs.onProcessingPrompt(isModelLoaded(modelName));
        Consumer<String> wrappedConsumer = piece -> {
            obs.onReplyChunk(piece);
            if (tokenConsumer != null) {
                tokenConsumer.accept(piece);
            }
        };
        return chatWithTools(modelName, messages, tools, wrappedConsumer, cancellationToken);
    }

    /**
     * Grammar-constrained structured JSON generation (using Ollama's {@code format}
     * JSON Schema parameter and {@code think: false} to suppress reasoning preambles).
     */
    default ChatTurnResult chatStructured(
            String modelName,
            List<ChatMessage> messages,
            JsonObject jsonSchema,
            int maxOutputTokens,
            InferenceObserver observer,
            CancellationToken cancellationToken) throws IOException {
        ModelClient scoped = maxOutputTokens > 0 ? withReplyBudget(maxOutputTokens) : this;
        return scoped.chatWithTools(modelName, messages, List.of(), piece -> {}, observer, cancellationToken);
    }

    default boolean isModelLoaded(String modelName) {
        return true;
    }

    default ModelClient withReplyBudget(int maxReplyTokens) {
        return this;
    }

    default void unloadModel(String modelName) throws IOException {
        // Default no-op for local servers that manage their own memory.
    }

    default String tuningDescription(String modelName) {
        return "";
    }

    default int recommendedMaxMemoryTokens(String modelName) {
        return 3072;
    }
}
