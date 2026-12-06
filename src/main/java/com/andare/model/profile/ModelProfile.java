package com.andare.model.profile;

/**
 * Strategy interface for hardware-aware local inference tuning per model family.
 */
public interface ModelProfile {

    String profileName();

    boolean matches(String modelName);

    ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware);

    default int recommendedMaxMemoryTokens(ModelInferenceOptions options) {
        int ctx = options.numCtx() != null ? options.numCtx() : 4096;
        return Math.max(1024, ctx - 1024);
    }

    default String describe(HardwareProfile hardware, ModelInferenceOptions resolved) {
        return String.format(
                "%s (%s, %.1f GiB RAM%s)",
                profileName(),
                resolved.summary(),
                hardware.totalMemoryGiB(),
                hardware.appleSilicon() ? " Apple Silicon" : "");
    }
}
