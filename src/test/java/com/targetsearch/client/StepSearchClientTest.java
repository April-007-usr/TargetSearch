package com.targetsearch.client;

import com.sun.net.httpserver.*;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

class StepSearchClientTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final AtomicInteger calls = new AtomicInteger();
    private HttpServer server;
    private StepSearchClient client;
    private volatile String mode = "normal";

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.setExecutor(workers);
        server.createContext("/mcp", this::reply); server.start();
        client = new StepSearchClient(url(), "local-secret-key", true, Duration.ofSeconds(2));
    }
    @AfterEach void stop() throws Exception { server.stop(0); workers.shutdownNow(); assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS)); }
    private String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"; }

    @Test void initializesDiscoversActualSchemaCallsSearchAndRetainsAuditsWithoutCredentials() {
        SourceResult result = client.search("MRGPRX2 knockout", 3, () -> false);
        assertEquals(SourceStatus.SUCCESS, result.status()); assertTrue(result.complete());
        assertEquals(List.of("initialize", "notifications/initialized", "tools/list", "tools/call"), requests.stream().map(row -> row.path("method").asText()).toList());
        JsonNode call = requests.get(3).path("params");
        assertEquals("web_search", call.path("name").asText()); assertEquals("MRGPRX2 knockout", call.path("arguments").path("query").asText());
        assertEquals(3, call.path("arguments").path("max_results").asInt());
        assertEquals("https://example.org/paper", result.records().get(0).path("sourceUrls").get(0).asText());
        assertEquals(4, result.requests().size());
        assertTrue(result.requests().stream().allMatch(audit -> audit.retrievedAt() != null && audit.httpStatus() >= 200));
        assertFalse(json.writeValueAsString(result).contains("local-secret-key"));
    }

    @Test void fetchMapsOnlySchemaSupportedParametersAndDisclosesLocalCharacterLimit() {
        SourceResult result = client.fetch("https://example.org/paper", 8000, () -> false);
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertEquals("web_fetch", requests.get(3).path("params").path("name").asText());
        assertEquals("https://example.org/paper", requests.get(3).path("params").path("arguments").path("url").asText());
        assertFalse(requests.get(3).path("params").path("arguments").has("max_chars"));
        assertFalse(result.metadata().path("remoteLimitApplied").asBoolean());
        assertTrue(result.limitations().stream().anyMatch(note -> note.contains("未声明")));
    }

    @Test void acceptsSseResponsesAndClosesTheNegotiatedSession() {
        mode = "sse";
        SourceResult result = client.search("MRGPRX2", 2, () -> false);
        assertTrue(result.complete(), result.limitations().toString());
        assertEquals("DELETE", result.requests().get(result.requests().size() - 1).method());
    }

    @ParameterizedTest @ValueSource(strings = {"http-error", "rpc-error", "tool-error", "wrong-id", "bad-json", "unsupported-schema", "missing-tool"})
    void failuresDoNotBecomeNoHitsOrExposeProviderErrorBodies(String value) {
        mode = value;
        SourceResult result = client.search("MRGPRX2", 2, () -> false);
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete());
        assertFalse(result.toString().contains("private-provider-error")); assertFalse(result.toString().contains("local-secret-key"));
        assertEquals(0, calls.get());
    }

    @Test void missingCredentialsDisableConnectionWithoutInventingNoHits() {
        SourceResult result = new StepSearchClient(url(), "", true, Duration.ofSeconds(1)).search("MRGPRX2", 2, () -> false);
        assertEquals(SourceStatus.NOT_CONFIGURED, result.status()); assertFalse(result.complete()); assertTrue(requests.isEmpty());
    }

    @Test void identifiesRealNameVerificationPrerequisiteWithoutReturningArbitraryProviderText() {
        mode = "real-name";
        SourceResult result = client.search("MRGPRX2", 2, () -> false);
        assertEquals(SourceStatus.FAILED, result.status());
        assertEquals("real_name_required", result.metadata().path("providerErrorType").asText());
        assertTrue(result.limitations().stream().anyMatch(note -> note.contains("实名认证")));
        assertFalse(result.toString().contains("private-provider-error"));
    }

    @Test void plainSearchTextDoesNotAuthorizeArbitraryLinksFromTheText() {
        mode = "plain-text";
        SourceResult result = client.search("MRGPRX2", 2, () -> false);
        assertTrue(result.complete()); assertTrue(result.records().get(0).path("sourceUrls").isEmpty());
        assertTrue(result.records().get(0).path("mcpResult").toString().contains("https://example.org/guessed"));
    }

    @Test void cancellationAndTimeoutStopWaitingAndKeepFailureAudit() {
        assertThrows(CancellationException.class, () -> client.search("MRGPRX2", 2, () -> true));
        mode = "slow";
        SourceResult result = new StepSearchClient(url(), "local-secret-key", true, Duration.ofMillis(100)).search("MRGPRX2", 2, () -> false);
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals(1, result.requests().size()); assertNotNull(result.requests().get(0).retrievedAt());
    }

    @Test void publicPagePolicyRejectsCredentialsInternalOrNonHttpUrls() {
        for (String value : List.of("file:///secret", "http://127.0.0.1/x", "http://localhost/x", "https://example.org/?api_key=secret", "https://user:secret@example.org/", "https://[::1]/"))
            assertFalse(StepSearchClient.publicUrl(value), value);
        assertTrue(StepSearchClient.publicUrl("https://pubmed.ncbi.nlm.nih.gov/101/"));
    }

    private void reply(HttpExchange exchange) throws java.io.IOException {
        assertEquals("Bearer local-secret-key", exchange.getRequestHeaders().getFirst("Authorization"));
        if (exchange.getRequestMethod().equals("DELETE")) { assertEquals("fixture-session", exchange.getRequestHeaders().getFirst("Mcp-Session-Id")); exchange.sendResponseHeaders(204, -1); exchange.close(); return; }
        JsonNode request = json.readTree(exchange.getRequestBody()); requests.add(request);
        if (mode.equals("slow")) try { Thread.sleep(500); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        String method = request.path("method").asText();
        if (method.equals("notifications/initialized")) { exchange.sendResponseHeaders(202, -1); exchange.close(); return; }
        var response = json.createObjectNode().put("jsonrpc", "2.0").put("id", request.path("id").asInt());
        var result = response.putObject("result");
        switch (method) {
            case "initialize" -> { result.put("protocolVersion", "2025-03-26"); result.putObject("capabilities"); result.putObject("serverInfo").put("name", "fixture").put("version", "1"); }
            case "tools/list" -> {
                var tools = result.putArray("tools");
                for (String name : List.of("web_search", "web_fetch")) {
                    var definition = tools.addObject().put("name", name);
                    var schema = definition.putObject("inputSchema").put("type", "object"); var props = schema.putObject("properties");
                    props.putObject(name.equals("web_search") ? "query" : "url").put("type", "string");
                    if (name.equals("web_search")) props.putObject("max_results").put("type", "integer").put("minimum", 1).put("maximum", 10);
                    schema.putArray("required").add(name.equals("web_search") ? "query" : "url");
                    if (mode.equals("unsupported-schema")) schema.withArray("required").add("unsupported");
                }
                if (mode.equals("missing-tool")) tools.removeAll();
            }
            case "tools/call" -> {
                if (mode.equals("tool-error")) result.put("isError", true).putArray("content").addObject().put("type", "text").put("text", "private-provider-error");
                else {
                    calls.incrementAndGet();
                    result.putArray("content").addObject().put("type", "text").put("text", mode.equals("plain-text") ? "Some arbitrary link https://example.org/guessed"
                            : "{\"results\":[{\"title\":\"Actual source\",\"url\":\"https://example.org/paper\",\"snippet\":\"Actual result\"}]}");
                }
            }
        }
        if (mode.equals("rpc-error")) { response.remove("result"); response.putObject("error").put("code", -1).put("message", "private-provider-error"); }
        if (mode.equals("wrong-id")) response.put("id", 999);
        String text = mode.equals("bad-json") ? "private-provider-error" : mode.equals("real-name")
                ? "{\"error\":{\"type\":\"real_name_required\",\"message\":\"private-provider-error\"}}" : response.toString();
        if (mode.equals("sse")) { text = ": ping\n\nevent: message\ndata: " + text + "\n\n"; exchange.getResponseHeaders().set("Mcp-Session-Id", "fixture-session"); }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        try { exchange.sendResponseHeaders(mode.equals("real-name") ? 403 : mode.equals("http-error") ? 503 : 200, bytes.length); try (var output = exchange.getResponseBody()) { output.write(bytes); } }
        catch (java.io.IOException ignored) { exchange.close(); }
    }
}
