package com.andare.model.profile;

/**
 * Conservative fallback profile for any other local coding or chat model
 * (e.g., Qwen Coder, DeepSeek Coder, Devstral, Llama).
 */
public final class DefaultModelProfile implements ModelProfile {

    public static final int DEFAULT_NUM_CTX = 4096;

    @Override
    public String profileName() {
        return "default-local";
    }

    @Override
    public boolean matches(String modelName) {
        return true;
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        if (hardware.isConstrainedMemory()) {
            return new ModelInferenceOptions(
                    DEFAULT_NUM_CTX,
                    0,
                    hardware.recommendedCpuThreads(),
                    128,
                    true,
                    true,
                    "2m",
                    0.2,
                    1500);
        }
        if (hardware.isModerateMemory()) {
            return new ModelInferenceOptions(8192, null, null, 256, false, true, "5m", 0.2, 2000);
        }
        return new ModelInferenceOptions(16384, null, null, 512, false, true, "5m", 0.2, 2800);
    }
}
