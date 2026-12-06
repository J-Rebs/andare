package com.andare.model.profile;

import java.util.Locale;
import java.util.Optional;

/**
 * Curated 100% local, zero-API-key model presets for Andare's Planner and Coder roles.
 */
public enum ModelPreset {

    MINISTRAL_PLANNER(
            "ministral",
            "hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M",
            2.15,
            "Ministral 3B Instruct (Q4_K_M, Metal GPU) — fast local planner, project explorer, and Helper Mode mentor"),

    MINISTRAL_REASONING(
            "ministral-reasoning",
            "hf.co/mistralai/Ministral-3-3B-Reasoning-2512-GGUF:Q4_K_M",
            2.00,
            "Ministral 3B Reasoning (Q4_K_M, Metal GPU) — fast 8 GB local reasoning coder (~25-35 tok/s)"),

    CODESTRAL_LOCAL(
            "codestral-local",
            "hf.co/viniciusianni/Mamba-Codestral-7B-v0.1-Q4_K_M-GGUF",
            3.86,
            "Mamba-Codestral 7B (Q4_K_M, Apache 2.0) — CPU mmap coder (best with heavy apps closed on 8 GB)"),

    MELLUM(
            "mellum",
            "hf.co/JetBrains/Mellum2.1-12B-A2.5B-Instruct-GGUF:MXFP4_MOE",
            6.55,
            "JetBrains Mellum 2.1 Instruct (12B-A2.5B MoE, Apache 2.0) — fast coding agent"),

    MELLUM_THINKING(
            "mellum-thinking",
            "hf.co/JetBrains/Mellum2.1-12B-A2.5B-Thinking-GGUF:MXFP4_MOE",
            6.55,
            "JetBrains Mellum 2.1 Thinking (12B-A2.5B MoE, Apache 2.0) — deeper step-by-step reasoning"),

    CODESTRAL_22B(
            "codestral-22b",
            "codestral:22b",
            13.30,
            "Codestral 22B (Q4_K_M) — flagship local Codestral for 24 GB+ RAM machines");

    private final String presetId;
    private final String modelId;
    private final double approxSizeGiB;
    private final String description;

    ModelPreset(String presetId, String modelId, double approxSizeGiB, String description) {
        this.presetId = presetId;
        this.modelId = modelId;
        this.approxSizeGiB = approxSizeGiB;
        this.description = description;
    }

    public String presetId() {
        return presetId;
    }

    public String modelId() {
        return modelId;
    }

    public double approxSizeGiB() {
        return approxSizeGiB;
    }

    public String description() {
        return description;
    }

    public static ModelPreset recommendedPlanner() {
        return MINISTRAL_PLANNER;
    }

    /**
     * Picks the fastest safe default local coding model for the host's RAM:
     * <ul>
     *   <li>&lt;= 10 GiB (e.g., 8 GB Mac): {@link #MINISTRAL_REASONING} (~2.00 GB on Metal GPU, zero SSD swap)</li>
     *   <li>11–22 GiB (e.g., 16 GB Mac): {@link #MELLUM} (~6.55 GB)</li>
     *   <li>24 GiB+: {@link #CODESTRAL_22B} (~13.3 GB)</li>
     * </ul>
     */
    public static ModelPreset recommendedCoderFor(HardwareProfile hardware) {
        if (hardware.isConstrainedMemory()) {
            return MINISTRAL_REASONING;
        }
        if (hardware.isModerateMemory()) {
            return MELLUM;
        }
        return CODESTRAL_22B;
    }

    public static Optional<ModelPreset> fromId(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (ModelPreset preset : values()) {
            if (preset.presetId.equals(normalized)
                    || preset.modelId.equalsIgnoreCase(value.trim())) {
                return Optional.of(preset);
            }
        }
        if ("codestral".equals(normalized)) {
            return Optional.of(CODESTRAL_LOCAL);
        }
        if ("reasoning".equals(normalized)) {
            return Optional.of(MINISTRAL_REASONING);
        }
        return Optional.empty();
    }

    public String memoryAdvisory(HardwareProfile hardware) {
        if (hardware.isConstrainedMemory() && approxSizeGiB > 3.5) {
            return String.format(
                    Locale.ROOT,
                    "Note: %s (~%.2f GiB) runs via CPU mmap (num_gpu=0) on a %.1f GiB Mac and may swap to SSD if an IDE/browser is open; use '/coder ministral-reasoning' for fast Metal GPU coding.",
                    presetId, approxSizeGiB, hardware.totalMemoryGiB());
        }
        return "";
    }
}
