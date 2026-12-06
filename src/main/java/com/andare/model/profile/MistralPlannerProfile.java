package com.andare.model.profile;

/**
 * Hardware-aware local tuning profile for Ministral 3B / Mistral 7B planner models.
 */
public final class MistralPlannerProfile implements ModelProfile {

    public static final String PROFILE_NAME = "ministral-planner";
    public static final double PLANNER_TEMPERATURE = 0.2;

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
        if (hardware.isConstrainedMemory()) {
            boolean compact3b = isCompact3bModel(modelName);
            int numCtx = compact3b ? 4096 : 2048;
            int numGpu = (hardware.appleSilicon() && compact3b) ? 20 : 0;
            int numBatch = compact3b ? 256 : 128;
            String keepAlive = compact3b ? "5m" : "1m";
            int numPredict = compact3b ? 900 : 700;
            return new ModelInferenceOptions(
                    numCtx,
                    numGpu,
                    hardware.recommendedCpuThreads(),
                    numBatch,
                    true,
                    true,
                    keepAlive,
                    PLANNER_TEMPERATURE,
                    numPredict);
        }
        if (hardware.isModerateMemory()) {
            return new ModelInferenceOptions(
                    6144, null, null, 256, false, true, "5m", PLANNER_TEMPERATURE, 1200);
        }
        return new ModelInferenceOptions(
                8192, null, null, 512, false, true, "5m", PLANNER_TEMPERATURE, 1600);
    }

    private static boolean isCompact3bModel(String modelName) {
        String lower = modelName.toLowerCase();
        return lower.contains("ministral") && lower.contains("3b");
    }

    static String leafName(String modelName) {
        String normalized = modelName.trim().toLowerCase();
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }
}
