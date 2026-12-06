package com.andare.model;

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
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/**
 * {@link ModelClient} for local OpenAI-compatible HTTP servers such as
 * {@code llama-server}, LM Studio, or local vLLM. Strictly local and requires
 * zero API keys.
 */
public class OpenAiCompatibleLocalClient implements ModelClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MODELS_TIMEOUT = Duration.ofSeconds(10);

    private final String baseUrl;
    private final HttpClient httpClient;
    private final int maxTokens;
    private final Gson gson = new Gson();

    public OpenAiCompatibleLocalClient(String baseUrl) {
        this(baseUrl, HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(), 1800);
    }

    public OpenAiCompatibleLocalClient(String baseUrl, HttpClient httpClient) {
        this(baseUrl, httpClient, 1800);
    }

    private OpenAiCompatibleLocalClient(String baseUrl, HttpClient httpClient, int maxTokens) {
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.baseUrl = normalized.endsWith("/v1") ? normalized : normalized + "/v1";
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.maxTokens = maxTokens;
    }

    @Override
    public String providerName() {
        return "openai-compatible";
    }

    @Override
    public String endpoint() {
        return baseUrl;
    }

    @Override
    public String connectionHint() {
        return "Start your local server (e.g., llama-server or LM Studio) at " + baseUrl + ".";
    }

    @Override
    public boolean supportsPull() {
        return false;
    }

    @Override
    public ModelClient withReplyBudget(int maxReplyTokens) {
        return maxReplyTokens > 0 ? new OpenAiCompatibleLocalClient(baseUrl, httpClient, maxReplyTokens) : this;
    }

    @Override
    public boolean isServerReachable() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/models"))
                    .timeout(MODELS_TIMEOUT)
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
                .uri(URI.create(baseUrl + "/models"))
                .timeout(MODELS_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Failed to list models (HTTP " + response.statusCode() + "): " + response.body());
        }
        JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
        List<String> names = new ArrayList<>();
        if (root.has("data") && root.get("data").isJsonArray()) {
            for (JsonElement element : root.getAsJsonArray("data")) {
                JsonObject obj = element.getAsJsonObject();
                if (obj.has("id")) {
                    names.add(obj.get("id").getAsString());
                }
            }
        }
        return names;
    }

    @Override
    public boolean isModelAvailable(String modelName) throws IOException {
        List<String> models = listModels();
        if (models.isEmpty()) {
            return true;
        }
        for (String id : models) {
            if (id.equalsIgnoreCase(modelName.trim())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void pullModel(String modelName, Consumer<PullProgress> progressConsumer) throws IOException {
        throw new IOException("Provider '" + providerName()
                + "' does not pull models over HTTP. Load '" + modelName + "' in your local server first.");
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
        CancellationToken token = cancellationToken == null ? CancellationToken.none() : cancellationToken;
        if (token.isCancelled()) {
            return "";
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("model", modelName);
        payload.addProperty("stream", true);
        payload.addProperty("max_tokens", maxTokens);

        JsonArray messageArray = new JsonArray();
        for (ChatMessage msg : messages) {
            JsonObject msgObj = new JsonObject();
            msgObj.addProperty("role", msg.role().apiValue());
            msgObj.addProperty("content", msg.content());
            messageArray.add(msgObj);
        }
        payload.add("messages", messageArray);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response = sendCancellable(request, token);
        if (response == null) {
            return "";
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String err = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new IOException("Failed to chat with model '" + modelName + "' (HTTP "
                    + response.statusCode() + "): " + err);
        }

        InputStream bodyStream = response.body();
        token.onCancel(() -> closeQuietly(bodyStream));
        StringBuilder fullReply = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
            String line;
            while (!token.isCancelled() && (line = reader.readLine()) != null) {
                if (line.isBlank() || !line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring("data:".length()).trim();
                if ("[DONE]".equals(data)) {
                    break;
                }
                JsonObject chunk = JsonParser.parseString(data).getAsJsonObject();
                if (chunk.has("choices") && chunk.get("choices").isJsonArray()) {
                    for (JsonElement el : chunk.getAsJsonArray("choices")) {
                        JsonObject choice = el.getAsJsonObject();
                        if (choice.has("delta") && choice.get("delta").isJsonObject()) {
                            JsonObject delta = choice.getAsJsonObject("delta");
                            if (delta.has("content") && !delta.get("content").isJsonNull()) {
                                String piece = delta.get("content").getAsString();
                                fullReply.append(piece);
                                if (tokenConsumer != null && !piece.isEmpty()) {
                                    tokenConsumer.accept(piece);
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException e) {
            if (token.isCancelled()) {
                return fullReply.toString();
            }
            throw e;
        }
        return fullReply.toString();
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

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException {
        try {
            return httpClient.send(request, handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("HTTP request interrupted", e);
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // Stream closed during cancellation.
        }
    }
}
