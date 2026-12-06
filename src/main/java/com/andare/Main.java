package com.andare;

import com.andare.lang.LanguageRegistry;
import com.andare.model.ModelClient;
import com.andare.model.ModelClientFactory;
import com.andare.model.profile.HardwareProfile;
import com.andare.runtime.LocalRuntime;
import com.andare.runtime.OllamaLocalRuntime;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Entrypoint for the Andare local coding companion CLI.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) {
        HardwareProfile hardware = HardwareProfile.detect();
        CliConfig config;
        try {
            config = CliConfig.parse(args, System.getenv(), hardware);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(2);
            return;
        }

        String pipedStdin = readPipedStdinIfPresent();
        ModelClient client = ModelClientFactory.create(
                config.provider(), config.host(), config.inferenceOverrides());
        Path runtimeLog = Path.of(System.getProperty("user.home"), ".andare", "ollama.log");
        LocalRuntime runtime = config.autoStartRuntime()
                ? new OllamaLocalRuntime(runtimeLog)
                : LocalRuntime.NOOP;

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                client.unloadModel(config.plannerModel());
                if (!config.coderModel().equals(config.plannerModel())) {
                    client.unloadModel(config.coderModel());
                }
            } catch (IOException ignored) {
                // Best-effort unload.
            }
            runtime.close();
        }, "andare-shutdown"));

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);

        try {
            AndareCli cli = new AndareCli(
                    config, hardware, client, runtime, new LanguageRegistry(), in, out);
            int code = cli.run(pipedStdin);
            System.exit(code);
        } catch (Exception e) {
            System.err.println("Andare failed: " + e.getMessage());
            System.exit(1);
        }
    }

    private static String readPipedStdinIfPresent() {
        try {
            if (System.console() != null || System.in.available() <= 0) {
                return "";
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while (System.in.available() > 0 && (n = System.in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}
