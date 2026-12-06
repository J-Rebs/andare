package com.andare.model.profile;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime inference options sent to a local model backend (such as Ollama).
 *
 * <p>Any {@code null} field means "no explicit opinion; let the backend decide"
 * or "no override" when used as user-supplied CLI overrides.
 */
public record ModelInferenceOptions(
        Integer numCtx,
        Integer numGpu,
        Integer numThread,
        Integer numBatch,
        Boolean lowVram,
        Boolean useMmap,
        String keepAlive,
        Double temperature,
        Integer numPredict) {

    public ModelInferenceOptions {
        if (numCtx != null && numCtx <= 0) {
            throw new IllegalArgumentException("numCtx must be positive, got: " + numCtx);
        }
        if (numGpu != null && numGpu < 0) {
            throw new IllegalArgumentException("numGpu must be >= 0, got: " + numGpu);
        }
        if (numThread != null && numThread <= 0) {
            throw new IllegalArgumentException("numThread must be positive, got: " + numThread);
        }
        if (numBatch != null && numBatch <= 0) {
            throw new IllegalArgumentException("numBatch must be positive, got: " + numBatch);
        }
        if (temperature != null && (temperature < 0.0 || temperature > 2.0)) {
            throw new IllegalArgumentException("temperature must be between 0.0 and 2.0, got: " + temperature);
        }
        if (numPredict != null && numPredict <= 0) {
            throw new IllegalArgumentException("numPredict must be positive, got: " + numPredict);
        }
    }

    public ModelInferenceOptions(
            Integer numCtx,
            Integer numGpu,
            Integer numThread,
            Integer numBatch,
            Boolean lowVram,
            Boolean useMmap,
            String keepAlive,
            Double temperature) {
        this(numCtx, numGpu, numThread, numBatch, lowVram, useMmap, keepAlive, temperature, null);
    }

    public static ModelInferenceOptions empty() {
        return new ModelInferenceOptions(null, null, null, null, null, null, null, null, null);
    }

    public ModelInferenceOptions withOverrides(ModelInferenceOptions overrides) {
        if (overrides == null) {
            return this;
        }
        return new ModelInferenceOptions(
                overrides.numCtx != null ? overrides.numCtx : this.numCtx,
                overrides.numGpu != null ? overrides.numGpu : this.numGpu,
                overrides.numThread != null ? overrides.numThread : this.numThread,
                overrides.numBatch != null ? overrides.numBatch : this.numBatch,
                overrides.lowVram != null ? overrides.lowVram : this.lowVram,
                overrides.useMmap != null ? overrides.useMmap : this.useMmap,
                overrides.keepAlive != null ? overrides.keepAlive : this.keepAlive,
                overrides.temperature != null ? overrides.temperature : this.temperature,
                overrides.numPredict != null ? overrides.numPredict : this.numPredict);
    }

    public boolean hasOptionsObjectFields() {
        return numCtx != null
                || numGpu != null
                || numThread != null
                || numBatch != null
                || lowVram != null
                || useMmap != null
                || temperature != null
                || numPredict != null;
    }

    public String summary() {
        List<String> parts = new ArrayList<>();
        if (numCtx != null) {
            parts.add("num_ctx=" + numCtx);
        }
        if (numGpu != null) {
            parts.add(numGpu == 0 ? "num_gpu=0 (CPU mmap)" : "num_gpu=" + numGpu + " (Metal)");
        }
        if (numThread != null) {
            parts.add("threads=" + numThread);
        }
        if (numBatch != null) {
            parts.add("batch=" + numBatch);
        }
        if (temperature != null) {
            parts.add("temp=" + temperature);
        }
        if (numPredict != null) {
            parts.add("max_out=" + numPredict);
        }
        if (Boolean.TRUE.equals(lowVram)) {
            parts.add("low_vram");
        }
        if (keepAlive != null && !keepAlive.isBlank()) {
            parts.add("keep_alive=" + keepAlive);
        }
        return parts.isEmpty() ? "backend defaults" : String.join(", ", parts);
    }
}
