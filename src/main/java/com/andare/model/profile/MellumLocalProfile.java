package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for JetBrains Mellum models
 * (e.g. {@code Mellum2.1-12B-A2.5B-Instruct} / {@code Thinking}).
 */
public final class MellumLocalProfile implements ModelProfile {

    public static final String PROFILE_NAME = "mellum-local";
    public static final double MELLUM_TEMPERATURE = 0.15;

    @Override
    public String profileName() {
        return PROFILE_NAME;
    }

    @Override
    public boolean matches(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        return modelName.trim().toLowerCase().contains("mellum");
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        boolean thinking = modelName.toLowerCase().contains("thinking");
        int numPredict = thinking ? 2400 : 1800;
        if (hardware.isConstrainedMemory()) {
            // 6.55 GB MoE on an 8 GB Mac must use pageable CPU mmap so macOS never freezes.
            return new ModelInferenceOptions(
                    4096,
                    0,
                    hardware.recommendedCpuThreads(),
                    128,
                    true,
                    true,
                    "1m",
                    MELLUM_TEMPERATURE,
                    numPredict);
        }
        if (hardware.isModerateMemory()) {
            return new ModelInferenceOptions(
                    8192,
                    null,
                    hardware.recommendedCpuThreads(),
                    256,
                    false,
                    true,
                    "5m",
                    MELLUM_TEMPERATURE,
                    numPredict + 400);
        }
        return new ModelInferenceOptions(
                16384,
                null,
                null,
                512,
                false,
                true,
                "5m",
                MELLUM_TEMPERATURE,
                3200);
    }
}
