package com.andare.model;

import com.andare.model.profile.ModelInferenceOptions;

/**
 * Factory for creating 100% local {@link ModelClient} instances.
 */
public final class ModelClientFactory {

    public static final String PROVIDER_OLLAMA = "ollama";
    public static final String PROVIDER_OPENAI_COMPATIBLE = "openai-compatible";

    public static final String DEFAULT_OLLAMA_HOST = "http://localhost:11434";
    public static final String DEFAULT_OPENAI_COMPATIBLE_HOST = "http://localhost:8080";

    private ModelClientFactory() {}

    public static ModelClient create(String provider, String host, ModelInferenceOptions overrides) {
        String normalizedProvider = provider == null || provider.isBlank()
                ? PROVIDER_OLLAMA
                : provider.trim().toLowerCase();
        if (PROVIDER_OLLAMA.equals(normalizedProvider)) {
            String resolvedHost = (host == null || host.isBlank()) ? DEFAULT_OLLAMA_HOST : host.trim();
            return new OllamaModelClient(resolvedHost, overrides);
        }
        if (PROVIDER_OPENAI_COMPATIBLE.equals(normalizedProvider)) {
            String resolvedHost = (host == null || host.isBlank()) ? DEFAULT_OPENAI_COMPATIBLE_HOST : host.trim();
            return new OpenAiCompatibleLocalClient(resolvedHost);
        }
        throw new IllegalArgumentException("Unsupported local provider: " + provider
                + " (supported: ollama, openai-compatible)");
    }
}
