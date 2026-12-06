package com.andare.tools;

import com.andare.model.ToolDefinition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs a single bounded terminal command inside the workspace root after
 * explicit {@code [y/N]} user approval.
 */
public final class RunCommandTool implements Tool {

    private static final int TIMEOUT_SECONDS = 30;
    private static final int MAX_OUTPUT_CHARS = 2000;

    private final WorkspaceGuard guard;
    private final ApprovalPrompt approvalPrompt;

    public RunCommandTool(WorkspaceGuard guard, ApprovalPrompt approvalPrompt) {
        this.guard = guard;
        this.approvalPrompt = approvalPrompt;
    }

    @Override
    public String name() {
        return "run_command";
    }

    @Override
    public String description() {
        return "Run a single read-only or build shell command inside the workspace root after [y/N] approval.";
    }

    @Override
    public String scopeAndLimits() {
        return "Mandatory [y/N] approval; closed stdin; " + TIMEOUT_SECONDS + "s timeout; " + MAX_OUTPUT_CHARS + "-char output cap.";
    }

    @Override
    public boolean isWriteOrExec() {
        return true;
    }

    @Override
    public String safetyWarning(Map<String, String> arguments) {
        String cmd = arguments == null ? "" : arguments.getOrDefault("command", "").toLowerCase();
        if (cmd.contains("rm ") || cmd.contains("sudo ") || cmd.contains("chmod ")
                || cmd.contains("git reset") || cmd.contains("git push") || cmd.contains(">")) {
            return "[!] CAUTION: Command may modify or delete files/state.";
        }
        return "";
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of("command", "Shell command to run in the workspace root"),
                List.of("command"));
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String cmd = arguments == null ? "" : arguments.getOrDefault("command", "");
        return "Run shell command: " + cmd;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String cmd = arguments == null ? "" : arguments.getOrDefault("command", "").trim();
        if (cmd.isEmpty()) {
            throw new IOException("Parameter 'command' must not be blank.");
        }
        String warn = safetyWarning(arguments);
        if (!approvalPrompt.approve("Run shell command", "$ " + cmd + " (in " + guard.root() + ")", warn)) {
            return "Command declined by user: " + cmd;
        }

        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", cmd);
        pb.directory(guard.root().toFile());
        pb.redirectInput(ProcessBuilder.Redirect.PIPE);
        pb.redirectErrorStream(true);

        Process proc = pb.start();
        try {
            proc.getOutputStream().close();
        } catch (IOException ignored) {
            // Closed stdin.
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        Thread readerThread = new Thread(() -> {
            try (InputStream in = proc.getInputStream()) {
                byte[] chunk = new byte[4096];
                int read;
                while ((read = in.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                }
            } catch (IOException ignored) {
                // Stream closed.
            }
        }, "andare-cmd-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        boolean finished;
        try {
            finished = proc.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
            }
            readerThread.join(1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("Command interrupted", e);
        }

        String raw = buffer.toString(StandardCharsets.UTF_8);
        if (raw.length() > MAX_OUTPUT_CHARS) {
            raw = raw.substring(0, MAX_OUTPUT_CHARS) + "\n...(truncated)";
        }
        if (!finished) {
            return "Timed out after " + TIMEOUT_SECONDS + "s.\n" + raw;
        }
        return "Exit code: " + proc.exitValue() + "\n" + raw;
    }
}
