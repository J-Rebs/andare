package com.andare.model.profile;

import java.util.List;

/**
 * Resolves the appropriate {@link ModelProfile} for a given local model name.
 */
public final class ModelProfileRegistry {

    private final List<ModelProfile> profiles;
    private final ModelProfile fallback;

    public ModelProfileRegistry() {
        this(
                List.of(
                        new LiquidLocalProfile(),
                        new QwenCoderProfile(),
                        new MellumLocalProfile(),
                        new CodestralLocalProfile(),
                        new MistralPlannerProfile()),
                new DefaultModelProfile());
    }

    public ModelProfileRegistry(List<ModelProfile> profiles, ModelProfile fallback) {
        this.profiles = List.copyOf(profiles);
        this.fallback = fallback;
    }

    public ModelProfile resolve(String modelName) {
        for (ModelProfile profile : profiles) {
            if (profile.matches(modelName)) {
                return profile;
            }
        }
        return fallback;
    }
}
