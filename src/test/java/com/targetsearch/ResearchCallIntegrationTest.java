package com.targetsearch;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/** 使用本地 HTTP 替身验证真实 Spring AI 链路，不访问 DeepSeek 或使用真实密钥。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ResearchCallIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicReference<JsonNode> REQUEST = new AtomicReference<>();
    private static volatile String mode = "success";
    private static final ExecutorService PROVIDER_THREADS = Executors.newCachedThreadPool();
    private static final HttpServer PROVIDER = startProvider();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.deepseek.base-url", () -> "http://127.0.0.1:" + PROVIDER.getAddress().getPort());
        registry.add("spring.ai.deepseek.api-key", () -> "test-only-key");
        registry.add("spring.ai.deepseek.chat.model", () -> "test-model");
        registry.add("spring.http.clients.read-timeout", () -> "500ms");
    }

    @BeforeEach
    void reset() {
        CALLS.set(0);
        REQUEST.set(null);
        mode = "success";
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.stop(0);
        PROVIDER_THREADS.shutdownNow();
    }

    @Test
    void returnsAnswerThroughControllerServiceAndSpringAi() throws Exception {
        HttpResponse<String> response = post("{\"target\":\" MRGPRX2 \"}");
        assertEquals(200, response.statusCode());
        JsonNode result = JSON.readTree(response.body());
        assertEquals("COMPLETED", result.path("status").asText());
        assertEquals("MRGPRX2", result.path("target").asText());
        assertEquals("本地替身回答", result.path("answer").asText());
        assertFalse(result.path("requestId").asText().isBlank());
        assertTrue(result.path("elapsedMs").asLong() >= 0);
        assertEquals(1, CALLS.get());
        assertEquals("test-model", REQUEST.get().path("model").asText());
        assertEquals("system", REQUEST.get().path("messages").get(0).path("role").asText());
        assertTrue(REQUEST.get().path("messages").get(1).path("content").asText().contains("MRGPRX2"));
        assertTrue(REQUEST.get().path("tools").isMissingNode() || REQUEST.get().path("tools").isNull());
    }

    @Test
    void rejectsInvalidInputWithoutCallingModel() throws Exception {
        for (String body : new String[]{"{}", "{\"target\":\"   \"}", "{\"target\":\"" + "A".repeat(81) + "\"}", "invalid-json"}) {
            HttpResponse<String> response = post(body);
            assertEquals(400, response.statusCode());
            assertFalse(JSON.readTree(response.body()).path("message").asText().isBlank());
        }
        assertEquals(0, CALLS.get());
    }

    @Test
    void providerFailureIsNotRetriedOrLeaked() throws Exception {
        mode = "error";
        HttpResponse<String> response = post("{\"target\":\"MRGPRX2\"}");
        assertEquals(502, response.statusCode());
        assertEquals("FAILED", JSON.readTree(response.body()).path("status").asText());
        assertFalse(response.body().contains("private-provider-detail"));
        assertEquals(1, CALLS.get());
    }

    @Test
    void readTimeoutReturnsGatewayTimeoutWithoutRetry() throws Exception {
        mode = "timeout";
        HttpResponse<String> response = post("{\"target\":\"MRGPRX2\"}");
        assertEquals(504, response.statusCode());
        assertTrue(JSON.readTree(response.body()).path("message").asText().contains("超时"));
        assertEquals(1, CALLS.get());
    }

    private HttpResponse<String> post(String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/research/tasks"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpServer startProvider() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(PROVIDER_THREADS);
            server.createContext("/chat/completions", exchange -> {
                CALLS.incrementAndGet();
                REQUEST.set(JSON.readTree(exchange.getRequestBody()));
                int status = "error".equals(mode) ? 500 : 200;
                if ("timeout".equals(mode)) {
                    try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                String body = status == 500 ? "{\"error\":\"private-provider-detail\"}" : """
                        {"id":"test-completion","object":"chat.completion","created":1,"model":"test-model",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"本地替身回答"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
                        """;
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                try {
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } finally { exchange.close(); }
            });
            server.start();
            return server;
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }
}
