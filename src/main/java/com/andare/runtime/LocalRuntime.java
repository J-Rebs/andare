package com.andare.runtime;

import com.andare.model.ModelClient;

import java.io.Closeable;
import java.io.PrintWriter;

/**
 * Lifecycle manager for a locally running model server.
 */
public interface LocalRuntime extends Closeable {

    LocalRuntime NOOP = new LocalRuntime() {
        @Override
        public boolean ensureRunning(ModelClient client, PrintWriter out) {
            return client.isServerReachable();
        }

        @Override
        public void close() {}
    };

    boolean ensureRunning(ModelClient client, PrintWriter out);

    @Override
    void close();
}
