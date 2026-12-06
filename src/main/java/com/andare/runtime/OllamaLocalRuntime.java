package com.andare.runtime;

import com.andare.model.ModelClient;
import com.andare.model.ModelClientFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Auto-starts a local {@code ollama serve} process when Ollama is configured on
 * localhost and not already running, and stops it cleanly on exit.
 */
public class OllamaLocalRuntime implements LocalRuntime {

    private static final Duration DEFAULT_STARTUP_TIMEOUT = Duration.ofSeconds(15);
    private static final long POLL_INTERVAL_MS = 250L;

    private final List<String> command;
    private final Path logFile;
    private final Duration startupTimeout;

    private Process managedProcess;

    public OllamaLocalRuntime(Path logFile) {
        this(List.of("ollama", "serve"), logFile, DEFAULT_STARTUP_TIMEOUT);
    }

    OllamaLocalRuntime(List<String> command, Path logFile, Duration startupTimeout) {
        this.command = List.copyOf(command);
        this.logFile = logFile;
        this.startupTimeout = startupTimeout;
    }

    @Override
    public synchronized boolean ensureRunning(ModelClient client, PrintWriter out) {
        if (client.isServerReachable()) {
            return true;
        }
        if (!ModelClientFactory.PROVIDER_OLLAMA.equalsIgnoreCase(client.providerName())) {
            return false;
        }
        if (!isLocalEndpoint(client.endpoint())) {
            return false;
        }
        if (managedProcess != null && managedProcess.isAlive()) {
            return waitUntilReachable(client);
        }

        out.println("Starting local Ollama runtime in the background...");
        out.flush();

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            String hostPort = extractHostPort(client.endpoint());
            if (hostPort != null) {
                pb.environment().put("OLLAMA_HOST", hostPort);
            }
            pb.redirectInput(ProcessBuilder.Redirect.PIPE);
            pb.redirectErrorStream(true);
            if (logFile != null) {
                if (logFile.getParent() != null) {
                    Files.createDirectories(logFile.getParent());
                }
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            } else {
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            }
            managedProcess = pb.start();
            try {
                managedProcess.getOutputStream().close();
            } catch (IOException ignored) {
                // Best-effort close on child stdin pipe.
            }
        } catch (IOException e) {
            out.println("Could not auto-start Ollama (" + e.getMessage() + ").");
            out.flush();
            return false;
        }

        boolean ready = waitUntilReachable(client);
        if (!ready) {
            out.println("Ollama process did not become ready within " + startupTimeout.toSeconds() + "s.");
            if (logFile != null) {
                out.println("See log: " + logFile);
            }
            out.flush();
            close();
        }
        return ready;
    }

    @Override
    public synchronized void close() {
        if (managedProcess == null) {
            return;
        }
        Process proc = managedProcess;
        managedProcess = null;
        if (!proc.isAlive()) {
            return;
        }
        proc.destroy();
        try {
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
        }
    }

    private boolean waitUntilReachable(ModelClient client) {
        long deadlineNanos = System.nanoTime() + startupTimeout.toNanos();
        while (System.nanoTime() < deadlineNanos) {
            if (managedProcess != null && !managedProcess.isAlive()) {
                return false;
            }
            if (client.isServerReachable()) {
                return true;
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return client.isServerReachable();
    }

    static boolean isLocalEndpoint(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            String host = uri.getHost();
            return "localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host)
                    || "::1".equals(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String extractHostPort(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            String host = uri.getHost();
            if (host == null) {
                return null;
            }
            int port = uri.getPort();
            return port > 0 ? host + ":" + port : host;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
