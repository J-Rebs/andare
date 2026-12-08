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

        assertEquals(ModelPreset.MINISTRAL_PLANNER, ModelPreset.recommendedPlannerFor(eightGbM2));
        assertEquals(ModelPreset.MINISTRAL_PLANNER, ModelPreset.recommendedCoderFor(eightGbM2));
        assertTrue(ModelPreset.LIQUID.modelId().contains("LFM3-1.7B"));
        assertEquals(ModelPreset.MINISTRAL_PLANNER, ModelPreset.recommendedPlannerFor(sixteenGb));
        assertEquals(ModelPreset.MELLUM, ModelPreset.recommendedCoderFor(sixteenGb));
        assertEquals(ModelPreset.CODESTRAL_22B, ModelPreset.recommendedCoderFor(thirtyTwoGb));
    }

    @Test
    void tunesLiquidMinistralCodestralAndMellumSafelyOnEightGbMac() {
        HardwareProfile eightGbM2 = new HardwareProfile(8L * HardwareProfile.BYTES_PER_GIB, 8, true);
        ModelProfileRegistry registry = new ModelProfileRegistry();

        ModelInferenceOptions liquid = registry.resolve(ModelPreset.LIQUID.modelId())
                .inferenceOptions(ModelPreset.LIQUID.modelId(), eightGbM2);
        assertEquals(4096, liquid.numCtx());
        assertEquals(99, liquid.numGpu());
        assertEquals(512, liquid.numBatch());
        assertEquals(0.1, liquid.temperature());
        assertEquals(512, liquid.numPredict());
        assertTrue(ModelPreset.LIQUID.memoryAdvisory(eightGbM2).isEmpty());

        ModelInferenceOptions ministral = registry.resolve(ModelPreset.MINISTRAL_PLANNER.modelId())
                .inferenceOptions(ModelPreset.MINISTRAL_PLANNER.modelId(), eightGbM2);
        assertEquals(8192, ministral.numCtx());
        assertEquals(20, ministral.numGpu());
        assertEquals(4, ministral.numThread());
        assertEquals(1800, ministral.numPredict());

        ModelInferenceOptions reasoning = registry.resolve(ModelPreset.MINISTRAL_REASONING.modelId())
                .inferenceOptions(ModelPreset.MINISTRAL_REASONING.modelId(), eightGbM2);
        assertEquals(8192, reasoning.numCtx());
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

        assertEquals(ModelPreset.LIQUID, ModelPreset.fromId("liquid-fast").orElseThrow());
        assertEquals(ModelPreset.LIQUID_BIG, ModelPreset.fromId("liquid-big").orElseThrow());
        assertEquals(ModelPreset.QWEN, ModelPreset.fromId("qwen").orElseThrow());

        ModelInferenceOptions liquidBig = registry.resolve(ModelPreset.LIQUID_BIG.modelId())
                .inferenceOptions(ModelPreset.LIQUID_BIG.modelId(), eightGbM2);
        assertEquals(99, liquidBig.numGpu());

        ModelInferenceOptions liquid8b = registry.resolve(ModelPreset.LIQUID_8B.modelId())
                .inferenceOptions(ModelPreset.LIQUID_8B.modelId(), eightGbM2);
        assertEquals(0, liquid8b.numGpu());
        assertFalse(ModelPreset.LIQUID_8B.memoryAdvisory(eightGbM2).isEmpty());

        ModelInferenceOptions qwen3b = registry.resolve(ModelPreset.QWEN.modelId())
                .inferenceOptions(ModelPreset.QWEN.modelId(), eightGbM2);
        assertEquals(24, qwen3b.numGpu());
        assertEquals(4096, qwen3b.numCtx());
        assertTrue(ModelPreset.QWEN.memoryAdvisory(eightGbM2).isEmpty());

        ModelInferenceOptions qwen7b = registry.resolve(ModelPreset.QWEN_7B.modelId())
                .inferenceOptions(ModelPreset.QWEN_7B.modelId(), eightGbM2);
        assertEquals(0, qwen7b.numGpu());
        assertFalse(ModelPreset.QWEN_7B.memoryAdvisory(eightGbM2).isEmpty());
    }
}
