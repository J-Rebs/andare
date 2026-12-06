package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for Codestral and Mamba-Codestral models.
 */
public final class CodestralLocalProfile implements ModelProfile {

    public static final String PROFILE_NAME = "codestral-local";
    public static final double CODER_TEMPERATURE = 0.15;

    @Override
    public String profileName() {
        return PROFILE_NAME;
    }

    @Override
    public boolean matches(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String leaf = MistralPlannerProfile.leafName(modelName);
        return leaf.contains("codestral");
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        if (hardware.isConstrainedMemory()) {
            return new ModelInferenceOptions(
                    4096,
                    0,
                    hardware.recommendedCpuThreads(),
                    128,
                    true,
                    true,
                    "2m",
                    CODER_TEMPERATURE,
                    1400);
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
                    CODER_TEMPERATURE,
                    2200);
        }
        return new ModelInferenceOptions(
                16384,
                null,
                null,
                512,
                false,
                true,
                "5m",
                CODER_TEMPERATURE,
                3000);
    }
}
