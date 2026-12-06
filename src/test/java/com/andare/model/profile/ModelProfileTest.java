package com.andare.model.profile;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelProfileTest {

    @Test
    void recommendsSafeLocalPresetsByRam() {
        HardwareProfile eightGbM2 = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        HardwareProfile sixteenGb = new HardwareProfile(16L * HardwareProfile.BYTES_PER_GIB, 10, true);
        HardwareProfile thirtyTwoGb = new HardwareProfile(32L * HardwareProfile.BYTES_PER_GIB, 12, true);

        assertEquals(ModelPreset.CODESTRAL_LOCAL, ModelPreset.recommendedCoderFor(eightGbM2));
        assertEquals(ModelPreset.MELLUM, ModelPreset.recommendedCoderFor(sixteenGb));
        assertEquals(ModelPreset.CODESTRAL_22B, ModelPreset.recommendedCoderFor(thirtyTwoGb));
    }

    @Test
    void tunesMinistralCodestralAndMellumSafelyOnEightGbMac() {
        HardwareProfile eightGbM2 = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        ModelProfileRegistry registry = new ModelProfileRegistry();

        ModelInferenceOptions ministral = registry.resolve(ModelPreset.MINISTRAL_PLANNER.modelId())
                .inferenceOptions(ModelPreset.MINISTRAL_PLANNER.modelId(), eightGbM2);
        assertEquals(4096, ministral.numCtx());
        assertEquals(20, ministral.numGpu());
        assertEquals(4, ministral.numThread());

        ModelInferenceOptions codestralLocal = registry.resolve(ModelPreset.CODESTRAL_LOCAL.modelId())
                .inferenceOptions(ModelPreset.CODESTRAL_LOCAL.modelId(), eightGbM2);
        assertEquals(0, codestralLocal.numGpu());
        assertEquals(Boolean.TRUE, codestralLocal.useMmap());
        assertEquals(Boolean.TRUE, codestralLocal.lowVram());

        ModelInferenceOptions mellum = registry.resolve(ModelPreset.MELLUM.modelId())
                .inferenceOptions(ModelPreset.MELLUM.modelId(), eightGbM2);
        assertEquals(0, mellum.numGpu());
        assertFalse(ModelPreset.MELLUM.memoryAdvisory(eightGbM2).isEmpty());
        assertTrue(ModelPreset.CODESTRAL_LOCAL.memoryAdvisory(eightGbM2).isEmpty());
    }
}
