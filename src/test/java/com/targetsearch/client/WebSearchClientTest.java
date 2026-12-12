package com.targetsearch.client;

import com.sun.net.httpserver.*;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

class WebSearchClientTest {
    private HttpServer server;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> request = new AtomicReference<>();
    private volatile String body = "{\"results\":[],\"unresponsive_engines\":[]}";
    private volatile String type = "application/json";
    private volatile int code = 200;
    private volatile boolean slow;
    private CountDownLatch entered;

    @BeforeEach void setup() throws Exception {
        entered = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers); server.createContext("/prefix/search", this::reply); server.start();
    }
    @AfterEach void close() throws Exception { server.stop(0); workers.shutdownNow(); assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS)); }
    private String base() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/prefix/"; }
    private WebSearchClient client() { return new WebSearchClient(true, base(), Duration.ofSeconds(2)); }
    private static String hit(String url) { return "{\"title\":\"MRGPRX2 &amp; biology\",\"url\":\"" + url + "\",\"content\":\"<b>Measured</b> result\",\"engine\":\"test-engine\",\"engines\":[\"test-engine\"],\"score\":1.2}"; }

    @Test void encodesQueryPreservesRankAndRawResponseButProducesPlainTextWithRealSourceUrls() {
        body = "{\"number_of_results\":0,\"results\":[" + hit("https://example.org/paper#part") + "," + hit("https://example.org/second") + "],\"unresponsive_engines\":[]}";
        SourceResult result = client().search("MRGPRX2 配体 + A&B", 1);
        assertEquals(SourceStatus.SUCCESS, result.status(), result.limitations().toString()); assertTrue(result.complete());
        assertEquals("q=MRGPRX2+%E9%85%8D%E4%BD%93+%2B+A%26B&format=json&pageno=1", request.get());
        assertEquals(1, result.total()); assertEquals(2, result.metadata().path("rawResponse").path("results").size());
        assertEquals(0, result.metadata().path("approximateBackendTotal").asInt()); assertTrue(result.metadata().path("selectionTruncated").asBoolean());
        var row = result.records().get(0); assertEquals("MRGPRX2 & biology", row.path("title").asText()); assertEquals("Measured result", row.path("text").asText());
        assertEquals("https://example.org/paper", row.path("url").asText()); assertEquals(row.path("url"), row.path("sourceUrls").get(0));
        assertEquals(row.path("url"), row.path("_links").path("self").path("href")); assertEquals(0, row.path("requestIndex").asInt());
        assertEquals(200, result.requests().get(0).httpStatus()); assertNotNull(result.requests().get(0).retrievedAt());
        assertEquals(1, calls.get()); assertEquals("first_page_candidates", result.metadata().path("scope").asText());
    }

    @Test void engineFailuresRetainOtherResultsAndAnEmptyPartialResponseIsNeverNoHits() {
        body = "{\"results\":[" + hit("https://example.org/paper") + "],\"unresponsive_engines\":[[\"google\",\"timeout\"]]}";
        SourceResult partial = client().search("MRGPRX2", 5);
        assertEquals(SourceStatus.SUCCESS, partial.status()); assertFalse(partial.complete()); assertEquals(1, partial.records().size());
        body = "{\"results\":[],\"unresponsive_engines\":[[\"google\",\"timeout\"]]}";
        SourceResult empty = client().search("MRGPRX2", 5);
        assertEquals(SourceStatus.FAILED, empty.status()); assertFalse(empty.complete());
    }

    @Test void deduplicatesNormalisedUrlsAndRejectsPrivateCredentialOrMalformedCandidatesWithExplicitLoss() {
        body = "{\"results\":[" + hit("http://127.0.0.1/private") + "," + hit("https://example.org/a#one") + ","
                + hit("https://example.org/a#two") + "," + hit("https://u:p@example.org/private") + ",{\"url\":\"https://example.org/no-title\"}]}";
        SourceResult result = client().search("MRGPRX2", 5);
        assertEquals(SourceStatus.SUCCESS, result.status()); assertFalse(result.complete()); assertEquals(1, result.records().size());
        assertEquals(3, result.metadata().path("rejectedResults").asInt()); assertEquals(1, result.metadata().path("duplicateResults").asInt());
        assertEquals(2, result.records().get(0).path("backendRank").asInt());
    }

    @Test void noHitsMeansOnlySuccessfulBoundedSearchAndDisabledSearchMakesNoRequest() {
        SourceResult empty = client().search("MRGPRX2", 5); assertEquals(SourceStatus.NO_HITS, empty.status()); assertTrue(empty.complete()); assertEquals(0, empty.total());
        var disabled = new WebSearchClient(false, base(), Duration.ofSeconds(1));
        assertFalse(disabled.configured()); SourceResult result = disabled.search("MRGPRX2", 5);
        assertEquals(SourceStatus.NOT_CONFIGURED, result.status()); assertTrue(result.requests().isEmpty()); assertEquals(1, calls.get());
    }

    @ParameterizedTest @ValueSource(ints = {301, 403, 429, 500, 503})
    void httpFailureHasAuditAndNeverRetriesOrExposesErrorBody(int status) {
        code = status; body = "private-provider-error";
        SourceResult result = client().search("MRGPRX2", 5);
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals(status, result.requests().get(0).httpStatus());
        assertEquals("HTTP_" + status, result.metadata().path("failureReason").asText());
        assertNotNull(result.requests().get(0).retrievedAt()); assertFalse(result.toString().contains(body)); assertEquals(1, calls.get());
    }

    @ParameterizedTest @ValueSource(strings = {"not-json", "null", "[]", "{}", "{\"results\":{}}", "{\"results\":[],\"error\":\"blocked\"}"})
    void invalidOrErrorResponsesAreNotNoHits(String value) {
        body = value; SourceResult result = client().search("MRGPRX2", 5);
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete()); assertEquals(1, calls.get());
    }

    @Test void rejectsHtmlAndOversizeResponsesBeforeParsing() {
        type = "text/html"; body = "<html>enable json</html>";
        assertEquals("EXPECTED_JSON", client().search("MRGPRX2", 5).metadata().path("failureReason").asText());
        type = "application/json"; body = " ".repeat(2_000_001);
        SourceResult result = client().search("MRGPRX2", 5);
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals(200, result.requests().get(0).httpStatus()); assertEquals(2, calls.get());
    }

    @Test void timeoutIncludesReadingTheBodyAndCancellationStopsTheActualWait() throws Exception {
        slow = true;
        SourceResult timed = new WebSearchClient(true, base(), Duration.ofMillis(150)).search("MRGPRX2", 5);
        assertEquals("TIMEOUT", timed.metadata().path("failureReason").asText()); assertFalse(timed.complete());
        entered = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean(); ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> future = caller.submit(() -> client().search("MRGPRX2", 5, cancelled::get));
            assertTrue(entered.await(2, TimeUnit.SECONDS)); cancelled.set(true);
            ExecutionException error = assertThrows(ExecutionException.class, () -> future.get(1, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, error.getCause());
        } finally { caller.shutdownNow(); assertTrue(caller.awaitTermination(2, TimeUnit.SECONDS)); }
    }

    @Test void validatesArgumentsBeforeNetworkAndAllowsConfiguredLocalEndpointOnlyAtServerSide() {
        assertThrows(IllegalArgumentException.class, () -> client().search("", 5));
        assertThrows(IllegalArgumentException.class, () -> client().search("x\n", 5));
        assertThrows(IllegalArgumentException.class, () -> client().search("x", 11));
        assertThrows(IllegalArgumentException.class, () -> new WebSearchClient(true, "http://user:pass@localhost:8888", Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new WebSearchClient(true, base() + "?key=secret", Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new WebSearchClient(true, base(), Duration.ZERO));
        assertEquals(0, calls.get());
    }

    private void reply(HttpExchange exchange) {
        calls.incrementAndGet(); request.set(exchange.getRequestURI().getRawQuery());
        try {
            assertNull(exchange.getRequestHeaders().getFirst("Authorization")); assertNull(exchange.getRequestHeaders().getFirst("Cookie"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type); exchange.sendResponseHeaders(code, bytes.length);
            if (slow) { exchange.getResponseBody().write(bytes, 0, 1); exchange.getResponseBody().flush(); entered.countDown(); Thread.sleep(10000); exchange.getResponseBody().write(bytes, 1, bytes.length - 1); }
            else exchange.getResponseBody().write(bytes);
        } catch (Exception ignored) { } finally { exchange.close(); }
    }
}
