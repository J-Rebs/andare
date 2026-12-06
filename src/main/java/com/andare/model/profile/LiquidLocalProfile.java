package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for Liquid AI LFM2 / LFM2.5 models
 * ({@code LFM2.5-1.2B-Instruct} ~0.68 GiB, {@code LFM2-2.6B} ~1.46 GiB).
 *
 * <p>Because LFM2/LFM2.5 weights are under 1.5 GiB, they fit completely on
 * Apple Silicon Metal GPU even on 8 GB Macs with generous context and zero SSD swap.
 */
public final class LiquidLocalProfile implements ModelProfile {

    public static final String PROFILE_NAME = "liquid-local";
    public static final double DEFAULT_TEMPERATURE = 0.15;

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
        return lower.contains("lfm2") || lower.contains("liquid");
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        if (hardware.isConstrainedMemory()) {
            return new ModelInferenceOptions(
                    8192,
                    hardware.appleSilicon() ? 99 : null,
                    hardware.recommendedCpuThreads(),
                    512,
                    false,
                    true,
                    "5m",
                    DEFAULT_TEMPERATURE,
                    1400);
        }
        return new ModelInferenceOptions(
                16384,
                null,
                null,
                512,
                false,
                true,
                "5m",
                DEFAULT_TEMPERATURE,
                2000);
    }
}
