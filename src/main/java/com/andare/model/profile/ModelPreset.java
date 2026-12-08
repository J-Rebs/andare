package com.andare.model.profile;

import java.util.Locale;
import java.util.Optional;

/**
 * Curated 100% local, zero-API-key model presets for Andare's Planner and Coder roles.
 */
public enum ModelPreset {

    LIQUID(
            "liquid",
            "hf.co/LiquidAI/LFM3-1.7B-GGUF:Q4_K_M",
            1.02,
            "Liquid LFM3 1.7B (alias: liquid-fast, Metal GPU num_gpu=99) — ultra-fast 8 GB default"),

    LIQUID_BIG(
            "liquid-big",
            "hf.co/LiquidAI/LFM2-2.6B-GGUF:Q4_K_M",
            1.46,
            "Liquid LFM2 2.6B (alias: liquid-2.6b, Metal GPU num_gpu=99) — bigger Metal-resident Liquid model"),

    LIQUID_8B(
            "liquid-8b",
            "hf.co/LiquidAI/LFM2.5-8B-A1B-GGUF:Q4_K_M",
            4.81,
            "Liquid LFM2.5 8B-A1B MoE (1B active params) — best on 16 GB+ (CPU mmap on 8 GB)"),

    LIQUID_1_2B(
            "liquid-1.2b",
            "hf.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF:Q4_K_M",
            0.68,
            "Liquid LFM2.5 1.2B Instruct (Q4_K_M, Metal GPU) — featherweight 0.68 GiB Liquid model"),

    QWEN(
            "qwen",
            "qwen2.5-coder:3b",
            1.93,
            "Qwen2.5-Coder 3B (Q4_K_M, Metal GPU) — purpose-built Java/code model for 8 GB Macs"),

    QWEN_7B(
            "qwen-7b",
            "qwen2.5-coder:7b",
            4.68,
            "Qwen2.5-Coder 7B (Q4_K_M) — strong coding model for 16 GB+ (CPU mmap on 8 GB)"),

    MINISTRAL_PLANNER(
            "ministral",
            "hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M",
            2.15,
            "Ministral 3B Instruct (Q4_K_M, Metal GPU) — richer /helper prose & deeper Java 21 reasoning"),

    MINISTRAL_REASONING(
            "ministral-reasoning",
            "hf.co/mistralai/Ministral-3-3B-Reasoning-2512-GGUF:Q4_K_M",
            2.00,
            "Ministral 3B Reasoning (Q4_K_M, Metal GPU) — step-by-step [THINK] reasoning coder"),

    CODESTRAL_LOCAL(
            "codestral-local",
            "hf.co/viniciusianni/Mamba-Codestral-7B-v0.1-Q4_K_M-GGUF",
            3.86,
            "Mamba-Codestral 7B (Q4_K_M, Apache 2.0) — CPU mmap coder (best with heavy apps closed on 8 GB)"),

    MELLUM(
            "mellum",
            "hf.co/JetBrains/Mellum2.1-12B-A2.5B-Instruct-GGUF:MXFP4_MOE",
            6.55,
            "JetBrains Mellum 2.1 MoE (12B-A2.5B, Apache 2.0) — fast 16 GB+ coding agent"),

    MELLUM_THINKING(
            "mellum-thinking",
            "hf.co/JetBrains/Mellum2.1-12B-A2.5B-Thinking-GGUF:MXFP4_MOE",
            6.55,
            "JetBrains Mellum 2.1 Thinking (12B-A2.5B, Apache 2.0) — deeper 16 GB+ reasoning"),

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
        return LIQUID;
    }

    public static ModelPreset recommendedPlannerFor(HardwareProfile hardware) {
        if (hardware.isConstrainedMemory()) {
            return LIQUID;
        }
        return MINISTRAL_PLANNER;
    }

    /**
     * Picks the fastest safe default local coding model for the host's RAM:
     * <ul>
     *   <li>&lt;= 10 GiB (e.g., 8 GB Mac): {@link #LIQUID} (LFM3-1.7B, ~1.02 GiB on Metal GPU, 0s swap)</li>
     *   <li>11–22 GiB (e.g., 16 GB Mac): {@link #MELLUM} (~6.55 GiB)</li>
     *   <li>24 GiB+: {@link #CODESTRAL_22B} (~13.3 GiB)</li>
     * </ul>
     */
    public static ModelPreset recommendedCoderFor(HardwareProfile hardware) {
        if (hardware.isConstrainedMemory()) {
            return LIQUID;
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
        if ("lfm".equals(normalized) || "lfm3".equals(normalized) || "lfm3-1.7b".equals(normalized)
                || "liquid-fast".equals(normalized)) {
            return Optional.of(LIQUID);
        }
        if ("lfm2.5".equals(normalized)) {
            return Optional.of(LIQUID_1_2B);
        }
        if ("lfm2".equals(normalized) || "liquid-2.6b".equals(normalized)) {
            return Optional.of(LIQUID_BIG);
        }
        if ("qwen2.5".equals(normalized) || "qwen-coder".equals(normalized) || "qwen-3b".equals(normalized)) {
            return Optional.of(QWEN);
        }
        if ("qwen2.5-7b".equals(normalized) || "qwen-coder-7b".equals(normalized)) {
            return Optional.of(QWEN_7B);
        }
        return Optional.empty();
    }

    public String memoryAdvisory(HardwareProfile hardware) {
        if (hardware.isConstrainedMemory() && approxSizeGiB > 3.5) {
            return String.format(
                    Locale.ROOT,
                    "Note: %s (~%.2f GiB) runs via CPU mmap (num_gpu=0) on a %.1f GiB Mac and may swap to SSD if an IDE/browser is open; use '/use liquid' or '/use ministral' for fast Metal GPU coding.",
                    presetId, approxSizeGiB, hardware.totalMemoryGiB());
        }
        return "";
    }
}
