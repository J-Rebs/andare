package com.andare.model;

import com.andare.model.profile.DefaultModelProfile;
import com.andare.model.profile.HardwareProfile;
import com.andare.model.profile.ModelInferenceOptions;
import com.andare.model.profile.ModelProfile;
import com.andare.model.profile.ModelProfileRegistry;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * {@link ModelClient} implementation talking to a local Ollama server over HTTP.
 */
public class OllamaModelClient implements ModelClient {

    public static final int DEFAULT_NUM_CTX = DefaultModelProfile.DEFAULT_NUM_CTX;

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration TAGS_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration PS_TIMEOUT = Duration.ofMillis(350);
    private static final Duration UNLOAD_TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;
    private final HttpClient httpClient;
    private final ModelProfileRegistry profileRegistry;
    private final HardwareProfile hardwareProfile;
    private final ModelInferenceOptions userOverrides;
    private final Gson gson = new Gson();

    public OllamaModelClient(String baseUrl) {
        this(baseUrl, ModelInferenceOptions.empty());
    }

    public OllamaModelClient(String baseUrl, ModelInferenceOptions userOverrides) {
        this(
                baseUrl,
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
                new ModelProfileRegistry(),
                HardwareProfile.detect(),
                userOverrides);
    }

    public OllamaModelClient(String baseUrl, HttpClient httpClient) {
        this(baseUrl, httpClient, new ModelProfileRegistry(), HardwareProfile.detect(), ModelInferenceOptions.empty());
    }

    public OllamaModelClient(
            String baseUrl,
            HttpClient httpClient,
            ModelProfileRegistry profileRegistry,
            HardwareProfile hardwareProfile,
            ModelInferenceOptions userOverrides) {
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.profileRegistry = Objects.requireNonNull(profileRegistry, "profileRegistry must not be null");
        this.hardwareProfile = Objects.requireNonNull(hardwareProfile, "hardwareProfile must not be null");
        this.userOverrides = userOverrides == null ? ModelInferenceOptions.empty() : userOverrides;
    }

    public ModelInferenceOptions resolveOptions(String modelName) {
        ModelProfile profile = profileRegistry.resolve(modelName);
        return profile.inferenceOptions(modelName, hardwareProfile).withOverrides(userOverrides);
    }

    @Override
    public String tuningDescription(String modelName) {
        ModelProfile profile = profileRegistry.resolve(modelName);
        ModelInferenceOptions resolved = resolveOptions(modelName);
        return profile.describe(hardwareProfile, resolved);
    }

    @Override
    public int recommendedMaxMemoryTokens(String modelName) {
        ModelProfile profile = profileRegistry.resolve(modelName);
        return profile.recommendedMaxMemoryTokens(resolveOptions(modelName));
    }

    @Override
    public ModelClient withReplyBudget(int maxReplyTokens) {
        if (maxReplyTokens <= 0) {
            return this;
        }
        ModelInferenceOptions override = new ModelInferenceOptions(
                null, null, null, null, null, null, null, null, maxReplyTokens);
        return new OllamaModelClient(
                baseUrl, httpClient, profileRegistry, hardwareProfile, userOverrides.withOverrides(override));
    }

    @Override
    public boolean isModelLoaded(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return true;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/ps"))
                    .timeout(PS_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return true;
            }
            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            if (!root.has("models") || !root.get("models").isJsonArray()) {
                return true;
            }
            String target = normalizeModelName(modelName);
            for (JsonElement element : root.getAsJsonArray("models")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject obj = element.getAsJsonObject();
                String candidate = obj.has("model") && !obj.get("model").isJsonNull()
                        ? obj.get("model").getAsString()
                        : (obj.has("name") && !obj.get("name").isJsonNull() ? obj.get("name").getAsString() : "");
                if (!candidate.isEmpty() && normalizeModelName(candidate).equalsIgnoreCase(target)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return true;
        }
    }

    @Override
    public String providerName() {
        return "ollama";
    }

    @Override
    public String endpoint() {
        return baseUrl;
    }

    @Override
    public String connectionHint() {
        return "Start Ollama locally (`ollama serve`) or ensure it is installed (`brew install ollama`).";
    }

    @Override
    public boolean supportsPull() {
        return true;
    }

    @Override
    public boolean isServerReachable() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/tags"))
                    .timeout(TAGS_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    @Override
    public List<String> listModels() throws IOException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/tags"))
                .timeout(TAGS_TIMEOUT)
                .GET()
                .build();

        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        ensureSuccess(response.statusCode(), response.body(), "list models");

        JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
        List<String> names = new ArrayList<>();
        if (root.has("models") && root.get("models").isJsonArray()) {
            for (JsonElement element : root.getAsJsonArray("models")) {
                JsonObject obj = element.getAsJsonObject();
                if (obj.has("name")) {
                    names.add(obj.get("name").getAsString());
                }
            }
        }
        return names;
    }

    @Override
    public boolean isModelAvailable(String modelName) throws IOException {
        String target = normalizeModelName(modelName);
        for (String installed : listModels()) {
            if (normalizeModelName(installed).equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void pullModel(String modelName, Consumer<PullProgress> progressConsumer) throws IOException {
        JsonObject payload = new JsonObject();
        payload.addProperty("name", modelName);
        payload.addProperty("stream", true);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/pull"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response = send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String errorBody = readAll(response.body());
            ensureSuccess(response.statusCode(), errorBody, "pull model '" + modelName + "'");
        }

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonObject chunk = JsonParser.parseString(line).getAsJsonObject();
                if (chunk.has("error")) {
                    throw new IOException("Ollama pull error: " + chunk.get("error").getAsString());
                }
                String status = chunk.has("status") ? chunk.get("status").getAsString() : "";
                long completed = chunk.has("completed") ? chunk.get("completed").getAsLong() : 0L;
                long total = chunk.has("total") ? chunk.get("total").getAsLong() : 0L;
                if (progressConsumer != null) {
                    progressConsumer.accept(new PullProgress(status, completed, total));
                }
            }
        }
    }

    @Override
    public String chat(String modelName, List<ChatMessage> messages, Consumer<String> tokenConsumer)
            throws IOException {
        return chat(modelName, messages, tokenConsumer, CancellationToken.none());
    }

    @Override
    public String chat(
            String modelName,
            List<ChatMessage> messages,
            Consumer<String> tokenConsumer,
            CancellationToken cancellationToken) throws IOException {
        return chatWithTools(modelName, messages, List.of(), tokenConsumer, cancellationToken).content();
    }

    @Override
    public ChatTurnResult chatWithTools(
            String modelName,
            List<ChatMessage> messages,
            List<ToolDefinition> tools,
            Consumer<String> tokenConsumer,
            CancellationToken cancellationToken) throws IOException {
        return chatWithTools(modelName, messages, tools, tokenConsumer, InferenceObserver.NOOP, cancellationToken);
    }

    @Override
    public ChatTurnResult chatWithTools(
            String modelName,
            List<ChatMessage> messages,
            List<ToolDefinition> tools,
            Consumer<String> tokenConsumer,
            InferenceObserver observer,
            CancellationToken cancellationToken) throws IOException {
        Boolean suppressThinking = isLfm3Model(modelName) ? Boolean.FALSE : null;
        return executeChat(modelName, messages, tools, null, null, suppressThinking, tokenConsumer, observer, cancellationToken);
    }

    @Override
    public ChatTurnResult chatStructured(
            String modelName,
            List<ChatMessage> messages,
            JsonObject jsonSchema,
            int maxOutputTokens,
            InferenceObserver observer,
            CancellationToken cancellationToken) throws IOException {
        Integer budgetOverride = maxOutputTokens > 0 ? maxOutputTokens : null;
        return executeChat(
                modelName,
                messages,
                List.of(),
                jsonSchema,
                budgetOverride,
                Boolean.FALSE,
                piece -> {},
                observer,
                cancellationToken);
    }

    private ChatTurnResult executeChat(
            String modelName,
            List<ChatMessage> messages,
            List<ToolDefinition> tools,
            JsonObject formatSchema,
            Integer maxPredictOverride,
            Boolean thinkFlag,
            Consumer<String> tokenConsumer,
            InferenceObserver observer,
            CancellationToken cancellationToken) throws IOException {
        CancellationToken token = cancellationToken == null ? CancellationToken.none() : cancellationToken;
        InferenceObserver obs = observer == null ? InferenceObserver.NOOP : observer;
        if (token.isCancelled()) {
            return new ChatTurnResult("", List.of(), ChatMetrics.empty());
        }

        ModelInferenceOptions resolvedOptions = resolveOptions(modelName);
        if (maxPredictOverride != null && maxPredictOverride > 0) {
            resolvedOptions = resolvedOptions.withOverrides(
                    new ModelInferenceOptions(null, null, null, null, null, null, null, null, maxPredictOverride));
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("model", modelName);
        payload.addProperty("stream", true);
        if (thinkFlag != null) {
            payload.addProperty("think", thinkFlag);
        }
        if (formatSchema != null) {
            payload.add("format", formatSchema);
        }

        if (resolvedOptions.keepAlive() != null && !resolvedOptions.keepAlive().isBlank()) {
            payload.addProperty("keep_alive", resolvedOptions.keepAlive());
        }

        if (resolvedOptions.hasOptionsObjectFields()) {
            JsonObject options = new JsonObject();
            if (resolvedOptions.numCtx() != null) {
                options.addProperty("num_ctx", resolvedOptions.numCtx());
            }
            if (resolvedOptions.numGpu() != null) {
                options.addProperty("num_gpu", resolvedOptions.numGpu());
            }
            if (resolvedOptions.numThread() != null) {
                options.addProperty("num_thread", resolvedOptions.numThread());
            }
            if (resolvedOptions.numBatch() != null) {
                options.addProperty("num_batch", resolvedOptions.numBatch());
            }
            if (resolvedOptions.lowVram() != null) {
                options.addProperty("low_vram", resolvedOptions.lowVram());
            }
            if (resolvedOptions.useMmap() != null) {
                options.addProperty("use_mmap", resolvedOptions.useMmap());
            }
            if (resolvedOptions.temperature() != null) {
                options.addProperty("temperature", resolvedOptions.temperature());
            }
            if (resolvedOptions.numPredict() != null) {
                options.addProperty("num_predict", resolvedOptions.numPredict());
            }
            payload.add("options", options);
        }

        if (tools != null && !tools.isEmpty()) {
            JsonArray toolArray = new JsonArray();
            for (ToolDefinition tool : tools) {
                toolArray.add(tool.toOllamaToolJson());
            }
            payload.add("tools", toolArray);
        }

        JsonArray messageArray = new JsonArray();
        for (ChatMessage msg : messages) {
            JsonObject msgObj = new JsonObject();
            msgObj.addProperty("role", msg.role().apiValue());
            msgObj.addProperty("content", msg.content());
            if (!msg.toolCalls().isEmpty()) {
                JsonArray tcArray = new JsonArray();
                for (ToolCall tc : msg.toolCalls()) {
                    JsonObject fn = new JsonObject();
                    fn.addProperty("name", tc.name());
                    JsonObject args = new JsonObject();
                    for (Map.Entry<String, String> entry : tc.arguments().entrySet()) {
                        args.addProperty(entry.getKey(), entry.getValue());
                    }
                    fn.add("arguments", args);
                    JsonObject tcObj = new JsonObject();
                    tcObj.add("function", fn);
                    tcArray.add(tcObj);
                }
                msgObj.add("tool_calls", tcArray);
            }
            messageArray.add(msgObj);
        }
        payload.add("messages", messageArray);

        byte[] payloadBytes = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
        obs.onSendingPayload(payloadBytes.length, messages.size(), tools == null ? 0 : tools.size());

        boolean warmInMemory = isModelLoaded(modelName);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/chat"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payloadBytes))
                .build();

        obs.onProcessingPrompt(warmInMemory);
        AtomicBoolean stopLoadWatch = new AtomicBoolean(false);
        Thread loadWatcher = null;
        if (!warmInMemory && obs != InferenceObserver.NOOP) {
            loadWatcher = startColdLoadWatcher(modelName, obs, token, stopLoadWatch);
        }
        HttpResponse<InputStream> response;
        try {
            response = sendCancellable(request, token);
        } finally {
            stopLoadWatch.set(true);
            if (loadWatcher != null) {
                loadWatcher.interrupt();
            }
        }
        if (response == null) {
            return new ChatTurnResult("", List.of(), ChatMetrics.empty());
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String errorBody = readAll(response.body());
            ensureSuccess(response.statusCode(), errorBody, "chat with model '" + modelName + "'");
        }

        InputStream bodyStream = response.body();
        token.onCancel(() -> closeQuietly(bodyStream));

        StringBuilder fullReply = new StringBuilder();
        List<ToolCall> toolCalls = new ArrayList<>();
        ChatMetrics metrics = ChatMetrics.empty();
        boolean inThinking = false;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
            String line;
            while (!token.isCancelled() && (line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonObject chunk = JsonParser.parseString(line).getAsJsonObject();
                if (chunk.has("error")) {
                    throw new IOException("Ollama chat error: " + chunk.get("error").getAsString());
                }
                if (chunk.has("message") && chunk.get("message").isJsonObject()) {
                    JsonObject msg = chunk.getAsJsonObject("message");
                    if (msg.has("thinking") && !msg.get("thinking").isJsonNull()) {
                        String thinkPiece = msg.get("thinking").getAsString();
                        if (!thinkPiece.isEmpty() && tokenConsumer != null) {
                            if (!inThinking) {
                                inThinking = true;
                                tokenConsumer.accept("[THINK]\n");
                            }
                            tokenConsumer.accept(thinkPiece);
                        }
                    }
                    if (msg.has("content") && !msg.get("content").isJsonNull()) {
                        String piece = msg.get("content").getAsString();
                        fullReply.append(piece);
                        if (!piece.isEmpty()) {
                            if (inThinking && tokenConsumer != null) {
                                inThinking = false;
                                tokenConsumer.accept("\n[/THINK]\n");
                            }
                            obs.onReplyChunk(piece);
                            if (tokenConsumer != null) {
                                tokenConsumer.accept(piece);
                            }
                        }
                    }
                    if (msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()) {
                        int before = toolCalls.size();
                        parseToolCalls(msg.getAsJsonArray("tool_calls"), toolCalls);
                        if (toolCalls.size() > before) {
                            obs.onToolCallRequested(toolCalls.get(before).name());
                        }
                    }
                }
                if (chunk.has("done") && chunk.get("done").getAsBoolean()) {
                    metrics = parseMetrics(chunk);
                    break;
                }
            }
        } catch (IOException e) {
            if (token.isCancelled()) {
                return new ChatTurnResult(fullReply.toString(), toolCalls, metrics);
            }
            throw e;
        }
        return new ChatTurnResult(fullReply.toString(), toolCalls, metrics);
    }

    @Override
    public void unloadModel(String modelName) throws IOException {
        if (modelName == null || modelName.isBlank()) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("model", modelName);
        payload.add("messages", new JsonArray());
        payload.addProperty("stream", false);
        payload.addProperty("keep_alive", 0);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/chat"))
                .timeout(UNLOAD_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() != 404 && (response.statusCode() < 200 || response.statusCode() >= 300)) {
            throw new IOException("Failed to unload model '" + modelName + "' (HTTP " + response.statusCode() + ")");
        }
    }

    private static void parseToolCalls(JsonArray array, List<ToolCall> target) {
        for (JsonElement element : array) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject obj = element.getAsJsonObject();
            JsonObject fn = obj.has("function") && obj.get("function").isJsonObject()
                    ? obj.getAsJsonObject("function")
                    : obj;
            if (!fn.has("name") || fn.get("name").isJsonNull()) {
                continue;
            }
            String name = fn.get("name").getAsString();
            Map<String, String> args = new LinkedHashMap<>();
            if (fn.has("arguments")) {
                JsonElement argsEl = fn.get("arguments");
                JsonObject argsObj = null;
                if (argsEl.isJsonObject()) {
                    argsObj = argsEl.getAsJsonObject();
                } else if (argsEl.isJsonPrimitive() && argsEl.getAsJsonPrimitive().isString()) {
                    try {
                        JsonElement parsed = JsonParser.parseString(argsEl.getAsString());
                        if (parsed.isJsonObject()) {
                            argsObj = parsed.getAsJsonObject();
                        }
                    } catch (RuntimeException ignored) {
                        // Malformed arguments JSON; leave empty map.
                    }
                }
                if (argsObj != null) {
                    for (Map.Entry<String, JsonElement> entry : argsObj.entrySet()) {
                        JsonElement val = entry.getValue();
                        if (val != null && !val.isJsonNull()) {
                            args.put(entry.getKey(),
                                    val.isJsonPrimitive() ? val.getAsString() : val.toString());
                        }
                    }
                }
            }
            target.add(new ToolCall(name, args));
        }
    }

    private static ChatMetrics parseMetrics(JsonObject chunk) {
        return new ChatMetrics(
                getInt(chunk, "prompt_eval_count"),
                getInt(chunk, "eval_count"),
                getLong(chunk, "prompt_eval_duration"),
                getLong(chunk, "eval_duration"),
                getLong(chunk, "load_duration"));
    }

    private static int getInt(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : 0;
    }

    private static long getLong(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsLong() : 0L;
    }

    private Thread startColdLoadWatcher(
            String modelName,
            InferenceObserver obs,
            CancellationToken token,
            AtomicBoolean stopFlag) {
        Thread watcher = new Thread(() -> {
            while (!stopFlag.get() && !token.isCancelled()) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (stopFlag.get() || token.isCancelled()) {
                    return;
                }
                if (isModelLoaded(modelName)) {
                    obs.onModelLoaded();
                    return;
                }
            }
        }, "andare-load-watcher");
        watcher.setDaemon(true);
        watcher.start();
        return watcher;
    }

    static String normalizeModelName(String modelName) {
        String trimmed = modelName.trim();
        return trimmed.contains(":") ? trimmed : trimmed + ":latest";
    }

    private static boolean isLfm3Model(String modelName) {
        return modelName != null && modelName.toLowerCase().contains("lfm3");
    }

    private HttpResponse<InputStream> sendCancellable(HttpRequest request, CancellationToken token)
            throws IOException {
        CompletableFuture<HttpResponse<InputStream>> future =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        token.onCancel(() -> future.cancel(true));
        try {
            return future.get();
        } catch (CancellationException e) {
            return null;
        } catch (InterruptedException e) {
            future.cancel(true);
            if (token.isCancelled()) {
                return null;
            }
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        } catch (ExecutionException e) {
            if (token.isCancelled()) {
                return null;
            }
            if (e.getCause() instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("HTTP request failed: " + e.getCause(), e.getCause());
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // Stream closed during cancellation.
        }
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler)
            throws IOException {
        try {
            return httpClient.send(request, bodyHandler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        }
    }

    private static void ensureSuccess(int statusCode, String body, String action) throws IOException {
        if (statusCode < 200 || statusCode >= 300) {
            throw new IOException("Failed to " + action + " (HTTP " + statusCode + "): " + body);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
