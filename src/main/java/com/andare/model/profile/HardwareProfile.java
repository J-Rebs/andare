package com.andare.model.profile;

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;

/**
 * Snapshot of the host machine's compute and memory resources used by
 * {@link ModelProfile} implementations and {@link ModelPreset} to choose
 * safe local inference settings.
 */
public record HardwareProfile(
        long totalMemoryBytes,
        int cpuCores,
        boolean appleSilicon) {

    public static final long BYTES_PER_GIB = 1024L * 1024L * 1024L;

    /** Threshold below which unified/system RAM needs strict anti-freeze tuning. */
    public static final long CONSTRAINED_RAM_BYTES = 10L * BYTES_PER_GIB;
    public static final long MODERATE_RAM_BYTES = 22L * BYTES_PER_GIB;

    public HardwareProfile {
        if (totalMemoryBytes <= 0) {
            throw new IllegalArgumentException("totalMemoryBytes must be positive");
        }
        if (cpuCores <= 0) {
            throw new IllegalArgumentException("cpuCores must be positive");
        }
    }

    public static HardwareProfile detect() {
        long totalRam = detectTotalMemoryBytes();
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        boolean isAppleSilicon = os.contains("mac") && (arch.contains("aarch64") || arch.contains("arm64"));
        return new HardwareProfile(totalRam, cores, isAppleSilicon);
    }

    public double totalMemoryGiB() {
        return totalMemoryBytes / (double) BYTES_PER_GIB;
    }

    public boolean isConstrainedMemory() {
        return totalMemoryBytes <= CONSTRAINED_RAM_BYTES;
    }

    public boolean isModerateMemory() {
        return totalMemoryBytes > CONSTRAINED_RAM_BYTES && totalMemoryBytes <= MODERATE_RAM_BYTES;
    }

    /**
     * On Apple Silicon, half of the cores on entry chips (e.g. M1/M2 8-core: 4P + 4E)
     * are performance cores. Limiting CPU matmul threads to performance cores keeps
     * latency lower and leaves efficiency cores free for macOS and IDE responsiveness.
     */
    public int recommendedCpuThreads() {
        if (appleSilicon) {
            return Math.max(2, cpuCores / 2);
        }
        return Math.max(2, cpuCores - 2);
    }

    private static long detectTotalMemoryBytes() {
        OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        if (bean instanceof com.sun.management.OperatingSystemMXBean sunBean) {
            long bytes = sunBean.getTotalMemorySize();
            if (bytes > 0) {
                return bytes;
            }
        }
        return 8L * BYTES_PER_GIB;
    }
}
