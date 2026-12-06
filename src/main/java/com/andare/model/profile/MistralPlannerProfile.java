package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for Ministral 3B (Instruct & Reasoning)
 * and Mistral 7B models.
 */
public final class MistralPlannerProfile implements ModelProfile {

    public static final String PROFILE_NAME = "ministral-local";
    public static final double PLANNER_TEMPERATURE = 0.2;
    public static final double REASONING_CODER_TEMPERATURE = 0.15;

    @Override
    public String profileName() {
        return PROFILE_NAME;
    }

    @Override
    public boolean matches(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        String leaf = leafName(modelName);
        return leaf.startsWith("ministral") || leaf.startsWith("mistral");
    }

    @Override
    public ModelInferenceOptions inferenceOptions(String modelName, HardwareProfile hardware) {
        boolean compact3b = isCompact3bModel(modelName);
        boolean reasoning = modelName != null && modelName.toLowerCase().contains("reasoning");
        double temp = reasoning ? REASONING_CODER_TEMPERATURE : PLANNER_TEMPERATURE;

        if (hardware.isConstrainedMemory()) {
            int numCtx = compact3b ? (reasoning ? 6144 : 4096) : 2048;
            int numGpu = (hardware.appleSilicon() && compact3b) ? 20 : 0;
            int numBatch = compact3b ? 256 : 128;
            String keepAlive = compact3b ? "2m" : "1m";
            int numPredict = compact3b ? (reasoning ? 2200 : 700) : 700;
            return new ModelInferenceOptions(
                    numCtx,
                    numGpu,
                    hardware.recommendedCpuThreads(),
                    numBatch,
                    true,
                    true,
                    keepAlive,
                    temp,
                    numPredict);
        }
        if (hardware.isModerateMemory()) {
            return new ModelInferenceOptions(
                    reasoning ? 8192 : 6144,
                    null,
                    null,
                    256,
                    false,
                    true,
                    "5m",
                    temp,
                    reasoning ? 2600 : 1200);
        }
        return new ModelInferenceOptions(
                reasoning ? 12288 : 8192,
                null,
                null,
                512,
                false,
                true,
                "5m",
                temp,
                reasoning ? 3200 : 1600);
    }

    private static boolean isCompact3bModel(String modelName) {
        if (modelName == null) {
            return false;
        }
        String lower = modelName.toLowerCase();
        return lower.contains("ministral") && lower.contains("3b");
    }

    static String leafName(String modelName) {
        String normalized = modelName.trim().toLowerCase();
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }
}
