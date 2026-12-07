package com.andare.tools;

import com.andare.lang.LanguagePack;
import com.andare.lang.LogIssue;
import com.andare.model.ToolDefinition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Runs the active {@link LanguagePack}'s build or test command after
 * {@code [y/N]} user approval, and parses failures via {@link LanguagePack#parseLog}.
 */
public final class RunBuildTestTool implements Tool {

    private static final int TIMEOUT_SECONDS = 90;
    private static final int MAX_OUTPUT_CHARS = 3500;

    private final WorkspaceGuard guard;
    private final LanguagePack languagePack;
    private final ApprovalPrompt approvalPrompt;

    public RunBuildTestTool(WorkspaceGuard guard, LanguagePack languagePack, ApprovalPrompt approvalPrompt) {
        this.guard = guard;
        this.languagePack = languagePack;
        this.approvalPrompt = approvalPrompt;
    }

    @Override
    public String name() {
        return "run_build_test";
    }

    @Override
    public String description() {
        return "Run the project's build/compile or test suite (e.g. mvn test or gradle test) after [y/N] approval.";
    }

    @Override
    public String scopeAndLimits() {
        return "Requires [y/N] approval; closed stdin; " + TIMEOUT_SECONDS + "s timeout; parses compiler/test errors.";
    }

    @Override
    public boolean isWriteOrExec() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return ToolDefinition.stringSchema(
                name(),
                description(),
                Map.of(
                        "action", "'build' (compile/test-compile) or 'test' (default 'test')",
                        "target", "Optional specific test class/method name"),
                List.of());
    }

    @Override
    public String describeAction(Map<String, String> arguments) {
        String action = arguments == null ? "test" : arguments.getOrDefault("action", "test");
        String target = arguments == null ? "" : arguments.getOrDefault("target", "");
        Optional<List<String>> cmd = resolveCommand(action, target);
        return cmd.map(c -> "Run " + String.join(" ", c)).orElse("Run project " + action);
    }

    public record BuildRunResult(boolean passed, boolean declined, String formattedOutput, List<LogIssue> issues) {}

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        String action = arguments == null ? "test" : arguments.getOrDefault("action", "test").trim();
        String target = arguments == null ? "" : arguments.getOrDefault("target", "").trim();
        return runStructured(action, target).formattedOutput();
    }

    public BuildRunResult runStructured(String action, String target) throws IOException {
        Optional<List<String>> maybeCmd = resolveCommand(action, target);
        if (maybeCmd.isEmpty()) {
            return new BuildRunResult(
                    true,
                    false,
                    "No build/test command detected for " + languagePack.displayName() + " at " + guard.root(),
                    List.of());
        }
        List<String> cmd = maybeCmd.get();
        String cmdDisplay = String.join(" ", cmd);
        if (!approvalPrompt.approve("Run build/test command", "$ " + cmdDisplay + " (in " + guard.root() + ")", "")) {
            return new BuildRunResult(
                    false,
                    true,
                    "Build/test execution declined by user: " + cmdDisplay,
                    List.of());
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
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
        }, "andare-build-reader");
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
            throw new IOException("Build/test interrupted", e);
        }

        String rawOut = buffer.toString(StandardCharsets.UTF_8);
        if (!finished) {
            return new BuildRunResult(
                    false,
                    false,
                    "FAILED (timed out after " + TIMEOUT_SECONDS + "s): " + cmdDisplay + "\n" + tail(rawOut, 1200),
                    List.of());
        }

        int exit = proc.exitValue();
        if (exit == 0) {
            return new BuildRunResult(
                    true,
                    false,
                    "PASSED (exit 0): " + cmdDisplay + "\n" + tail(rawOut, 1200),
                    List.of());
        }

        List<LogIssue> issues = languagePack.parseLog(rawOut, guard.root());
        StringBuilder sb = new StringBuilder();
        sb.append("FAILED (exit ").append(exit).append("): ").append(cmdDisplay).append('\n');
        if (!issues.isEmpty()) {
            sb.append(LogIssue.formatIssues(issues, guard.root(), MAX_OUTPUT_CHARS - 300));
        } else {
            sb.append(tail(rawOut, MAX_OUTPUT_CHARS - 200));
        }
        return new BuildRunResult(false, false, sb.toString(), issues);
    }

    private Optional<List<String>> resolveCommand(String action, String target) {
        if ("build".equalsIgnoreCase(action) || "compile".equalsIgnoreCase(action)) {
            return languagePack.defaultBuildCommand(guard.root());
        }
        return languagePack.defaultTestCommand(guard.root(), target);
    }

    private static String tail(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text.trim();
        }
        return "...\n" + text.substring(text.length() - maxChars).trim();
    }
}
