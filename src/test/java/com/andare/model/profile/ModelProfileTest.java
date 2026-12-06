package com.andare.model.profile;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelProfileTest {

    @Test
    void recommendsSafeFastLocalPresetsByRam() {
        HardwareProfile eightGbM2 = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        HardwareProfile sixteenGb = new HardwareProfile(16L * HardwareProfile.BYTES_PER_GIB, 10, true);
        HardwareProfile thirtyTwoGb = new HardwareProfile(32L * HardwareProfile.BYTES_PER_GIB, 12, true);

        assertEquals(ModelPreset.MINISTRAL_REASONING, ModelPreset.recommendedCoderFor(eightGbM2));
        assertEquals(ModelPreset.MELLUM, ModelPreset.recommendedCoderFor(sixteenGb));
        assertEquals(ModelPreset.CODESTRAL_22B, ModelPreset.recommendedCoderFor(thirtyTwoGb));
    }

    @Test
    void tunesMinistralInstructReasoningCodestralAndMellumSafelyOnEightGbMac() {
        HardwareProfile eightGbM2 = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        ModelProfileRegistry registry = new ModelProfileRegistry();

        ModelInferenceOptions ministral = registry.resolve(ModelPreset.MINISTRAL_PLANNER.modelId())
                .inferenceOptions(ModelPreset.MINISTRAL_PLANNER.modelId(), eightGbM2);
        assertEquals(4096, ministral.numCtx());
        assertEquals(20, ministral.numGpu());
        assertEquals(4, ministral.numThread());
        assertEquals(700, ministral.numPredict());

        ModelInferenceOptions reasoning = registry.resolve(ModelPreset.MINISTRAL_REASONING.modelId())
                .inferenceOptions(ModelPreset.MINISTRAL_REASONING.modelId(), eightGbM2);
        assertEquals(6144, reasoning.numCtx());
        assertEquals(20, reasoning.numGpu());
        assertEquals(2200, reasoning.numPredict());
        assertTrue(ModelPreset.MINISTRAL_REASONING.memoryAdvisory(eightGbM2).isEmpty());

        ModelInferenceOptions codestralLocal = registry.resolve(ModelPreset.CODESTRAL_LOCAL.modelId())
                .inferenceOptions(ModelPreset.CODESTRAL_LOCAL.modelId(), eightGbM2);
        assertEquals(0, codestralLocal.numGpu());
        assertEquals(Boolean.TRUE, codestralLocal.useMmap());
        assertEquals(Boolean.TRUE, codestralLocal.lowVram());
        assertFalse(ModelPreset.CODESTRAL_LOCAL.memoryAdvisory(eightGbM2).isEmpty());

        ModelInferenceOptions mellum = registry.resolve(ModelPreset.MELLUM.modelId())
                .inferenceOptions(ModelPreset.MELLUM.modelId(), eightGbM2);
        assertEquals(0, mellum.numGpu());
        assertFalse(ModelPreset.MELLUM.memoryAdvisory(eightGbM2).isEmpty());
    }
}
