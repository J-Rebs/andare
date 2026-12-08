package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for Qwen2.5-Coder / Qwen3 local models
 * (e.g. {@code qwen2.5-coder:3b}, ~1.93 GiB on 8 GB Apple Silicon, and
 * {@code qwen2.5-coder:7b}, ~4.68 GiB on 16 GB+).
 */
public final class QwenCoderProfile implements ModelProfile {

    public static final String PROFILE_NAME = "qwen-coder";
    public static final double DEFAULT_TEMPERATURE = 0.1;

    @Override
    public String profileName() {
        return PROFILE_NAME;
    }

    @Override
    public boolean matches(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String lower = modelName.trim().toLowerCase();
        return lower.contains("qwen");
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        String lower = modelName == null ? "" : modelName.toLowerCase();
        boolean isLarge = lower.contains("7b") || lower.contains("14b") || lower.contains("32b");
        if (hardware.isConstrainedMemory()) {
            if (isLarge) {
                return new ModelInferenceOptions(
                        4096,
                        0,
                        hardware.recommendedCpuThreads(),
                        128,
                        true,
                        true,
                        "5m",
                        DEFAULT_TEMPERATURE,
                        768);
            }
            return new ModelInferenceOptions(
                    4096,
                    hardware.appleSilicon() ? 24 : null,
                    hardware.recommendedCpuThreads(),
                    256,
                    false,
                    true,
                    "5m",
                    DEFAULT_TEMPERATURE,
                    768);
        }
        return new ModelInferenceOptions(
                8192,
                hardware.appleSilicon() ? 99 : null,
                null,
                512,
                false,
                true,
                "5m",
                DEFAULT_TEMPERATURE,
                1024);
    }
}
