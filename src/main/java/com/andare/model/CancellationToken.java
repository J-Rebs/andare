package com.andare.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cooperative cancellation token for aborting an in-flight model request.
 */
public final class CancellationToken {

    private static final CancellationToken NONE = new CancellationToken();

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final List<Runnable> listeners = new ArrayList<>();

    public static CancellationToken none() {
        return NONE;
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public void onCancel(Runnable listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        if (this == NONE) {
            return;
        }
        boolean runNow;
        synchronized (listeners) {
            runNow = cancelled.get();
            if (!runNow) {
                listeners.add(listener);
            }
        }
        if (runNow) {
            runQuietly(listener);
        }
    }

    public void cancel() {
        if (this == NONE) {
            return;
        }
        List<Runnable> toRun;
        synchronized (listeners) {
            if (!cancelled.compareAndSet(false, true)) {
                return;
            }
            toRun = List.copyOf(listeners);
            listeners.clear();
        }
        for (Runnable listener : toRun) {
            runQuietly(listener);
        }
    }

    private static void runQuietly(Runnable listener) {
        try {
            listener.run();
        } catch (RuntimeException ignored) {
            // Best-effort abort callback.
        }
    }
}
