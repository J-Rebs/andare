package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for Liquid AI LFM3 / LFM2 / LFM2.5 models
 * (targeting {@code LFM3-1.7B-GGUF:Q4_K_M}, ~1.02 GiB).
 *
 * <p>Fits 100% inside Apple Silicon Metal GPU wired memory ({@code num_gpu = 99}),
 * eliminating CPU layer spill and enabling &lt; 1s prompt prefill with ~60–80+ tok/s decode.
 */
public final class LiquidLocalProfile implements ModelProfile {

    public static final String PROFILE_NAME = "liquid-lfm3";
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
        return lower.contains("lfm3") || lower.contains("lfm2") || lower.contains("liquid");
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        String lower = modelName == null ? "" : modelName.toLowerCase();
        boolean isLargeMoe = lower.contains("8b") || lower.contains("24b");
        if (hardware.isConstrainedMemory()) {
            if (isLargeMoe) {
                return new ModelInferenceOptions(
                        4096,
                        0,
                        hardware.recommendedCpuThreads(),
                        128,
                        true,
                        true,
                        "5m",
                        DEFAULT_TEMPERATURE,
                        512);
            }
            return new ModelInferenceOptions(
                    4096,
                    hardware.appleSilicon() ? 99 : null,
                    hardware.recommendedCpuThreads(),
                    512,
                    false,
                    true,
                    "5m",
                    DEFAULT_TEMPERATURE,
                    512);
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
                768);
    }
}
