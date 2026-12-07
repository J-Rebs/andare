package com.andare.model;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OllamaModelClientTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastChatPayload = new AtomicReference<>("");

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tags", exchange -> {
            byte[] body = "{\"models\":[{\"name\":\"ministral:latest\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/api/ps", exchange -> {
            byte[] body = "{\"models\":[{\"name\":\"ministral:latest\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/api/chat", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastChatPayload.set(reqBody);
            String ndjson = "{\"message\":{\"role\":\"assistant\",\"content\":\"Hello \"},\"done\":false}\n"
                    + "{\"message\":{\"role\":\"assistant\",\"content\":\"Andare!\"},\"done\":true,\"eval_count\":2,\"eval_duration\":100000000}\n";
            byte[] bytes = ndjson.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void listsChecksAvailabilityStreamsChatAndUnloads() throws IOException {
        OllamaModelClient client = new OllamaModelClient(baseUrl);
        assertTrue(client.isServerReachable());
        assertTrue(client.isModelAvailable("ministral"));
        assertFalse(client.isModelAvailable("nonexistent"));
        assertTrue(client.isModelLoaded("ministral"));

        StringBuilder streamed = new StringBuilder();
        ChatTurnResult res = client.chatWithTools(
                "ministral",
                List.of(ChatMessage.of(ChatMessage.Role.USER, "Hi")),
                List.of(),
                streamed::append,
                CancellationToken.none());

        assertEquals("Hello Andare!", res.content());
        assertEquals("Hello Andare!", streamed.toString());
        assertEquals(2, res.metrics().outputTokens());

        client.unloadModel("ministral");
        assertTrue(lastChatPayload.get().contains("\"keep_alive\":0"));
    }

    @Test
    void chatStructuredSendsGrammarFormatAndDisablesThinking() throws IOException {
        OllamaModelClient client = new OllamaModelClient(baseUrl);
        com.google.gson.JsonObject schema = new com.google.gson.JsonObject();
        schema.addProperty("type", "object");

        ChatTurnResult res = client.chatStructured(
                "hf.co/LiquidAI/LFM3-1.7B-GGUF:Q4_K_M",
                List.of(ChatMessage.of(ChatMessage.Role.USER, "Route task")),
                schema,
                180,
                InferenceObserver.NOOP,
                CancellationToken.none());

        assertEquals("Hello Andare!", res.content());
        String payload = lastChatPayload.get();
        assertTrue(payload.contains("\"think\":false"), payload);
        assertTrue(payload.contains("\"format\":{\"type\":\"object\"}"), payload);
        assertTrue(payload.contains("\"num_predict\":180"), payload);
    }
}
