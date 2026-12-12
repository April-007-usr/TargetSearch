package com.targetsearch.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class RcsbClientTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final CollectionProperties config = new CollectionProperties();
    private final List<JsonNode> queries = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private RcsbClient client;
    private String mode = "success";

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(threads);
        server.createContext("/rcsb", this::respond);
        server.start();
        config.getEndpoints().put("rcsb", "http://127.0.0.1:" + server.getAddress().getPort() + "/rcsb");
        config.setPageSize(2);
        config.setMaxPages(3);
        config.setTimeout(Duration.ofSeconds(2));
        client = new RcsbClient(new OfficialApiHttpClient(config), config);
    }

    @AfterEach void stop() {
        server.stop(0);
        threads.shutdownNow();
    }

    @Test void queriesExactUniProtReferenceAndExperimentalEntriesWithAuditedPagination() {
        SourceResult result = client.collect(" q96lb1 ");
        assertEquals("rcsb", result.source());
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(result.complete());
        assertEquals(3, result.total());
        assertEquals(List.of("7VV5", "7VV6", "pdb_1000axyz"), result.records().stream().map(row -> row.path("identifier").asText()).toList());
        assertEquals("raw-search-hit", result.records().get(0).path("extra").asText());
        assertEquals(2, queries.size());
        JsonNode query = queries.get(0);
        assertEquals("entry", query.path("return_type").asText());
        assertEquals("and", query.path("query").path("logical_operator").asText());
        assertEquals("rcsb_polymer_entity_container_identifiers.reference_sequence_identifiers.database_accession",
                query.path("query").path("nodes").get(0).path("parameters").path("attribute").asText());
        assertEquals("exact_match", query.path("query").path("nodes").get(0).path("parameters").path("operator").asText());
        assertEquals("Q96LB1", query.path("query").path("nodes").get(0).path("parameters").path("value").asText());
        assertEquals("UniProt", query.path("query").path("nodes").get(1).path("parameters").path("value").asText());
        assertEquals("experimental", query.path("request_options").path("results_content_type").get(0).asText());
        assertEquals("asc", query.path("request_options").path("sort").get(0).path("direction").asText());
        assertEquals(0, query.path("request_options").path("paginate").path("start").asInt());
        assertEquals(2, queries.get(1).path("request_options").path("paginate").path("start").asInt());
        assertEquals(2, result.requests().size());
        for (RequestAudit audit : result.requests()) {
            assertEquals("POST", audit.method());
            assertEquals(200, audit.httpStatus());
            assertNotNull(audit.requestBody());
            assertNotNull(audit.requestedAt());
            assertNotNull(audit.retrievedAt());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"no-hits-204", "no-hits-200"})
    void distinguishesNoHitsFromFailure(String value) {
        mode = value;
        SourceResult result = client.collect("Q96LB1");
        assertEquals(SourceStatus.NO_HITS, result.status());
        assertTrue(result.complete());
        assertEquals(0, result.total());
        assertTrue(result.records().isEmpty());
        assertEquals(1, result.requests().size());
    }

    @Test void keepsPartialRecordsAndAuditWhenLaterPageFailsWithoutRetry() {
        mode = "later-http-error";
        SourceResult result = client.collect("Q96LB1");
        assertEquals(SourceStatus.FAILED, result.status());
        assertFalse(result.complete());
        assertEquals(3, result.total());
        assertEquals(2, result.records().size());
        assertEquals(2, queries.size());
        assertEquals(503, result.requests().get(1).httpStatus());
        assertTrue(result.limitations().stream().anyMatch(text -> text.contains("HTTP 503")));
        assertFalse(result.toString().contains("private-server-error"));
    }

    @Test void pageLimitIsExplicitlyIncomplete() {
        config.setMaxPages(1);
        SourceResult result = client.collect("Q96LB1");
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertFalse(result.complete());
        assertEquals(2, result.records().size());
        assertEquals(3, result.total());
        assertEquals(1, queries.size());
        assertTrue(result.limitations().stream().anyMatch(text -> text.contains("分页采集上限")));
    }

    @ParameterizedTest @ValueSource(strings = {"duplicate", "duplicate-alias", "changed-total", "later-204"})
    void inconsistentPaginationCannotBecomeComplete(String value) {
        mode = value;
        SourceResult result = client.collect("Q96LB1");
        assertEquals(SourceStatus.FAILED, result.status());
        assertFalse(result.complete());
        assertEquals(2, result.records().size());
        assertEquals(3, result.total());
        assertEquals(2, queries.size());
    }

    @ParameterizedTest @ValueSource(strings = {"wrong-type", "invalid-id", "empty-page", "missing-hits", "invalid-total", "negative-total", "non-json"})
    void malformedResponsesAreFailuresNotNoHits(String value) {
        mode = value;
        SourceResult result = client.collect("Q96LB1");
        assertEquals(SourceStatus.FAILED, result.status());
        assertFalse(result.complete());
        assertEquals(1, queries.size());
        assertFalse(result.limitations().isEmpty());
    }

    @Test void shorterPagesAdvanceByReturnedCountWithoutSkippingRecords() {
        mode = "short-pages";
        SourceResult result = client.collect("Q96LB1");
        assertTrue(result.complete());
        assertEquals(3, result.records().size());
        assertEquals(List.of(0, 1, 2), queries.stream().map(q -> q.path("request_options").path("paginate").path("start").asInt()).toList());
    }

    @Test void invalidAccessionDoesNotMakeNetworkRequests() {
        for (String accession : new String[]{null, "", "MRGPRX2", "Q96LB1-2", "Q96LB1 OR P12345"}) {
            assertEquals(SourceStatus.FAILED, client.collect(accession).status());
        }
        assertTrue(queries.isEmpty());
    }

    @Test void supportsTenCharacterUniProtAccessions() {
        mode = "no-hits-204";
        assertEquals(SourceStatus.NO_HITS, client.collect("A0A023GPI8").status());
        assertEquals("A0A023GPI8", queries.get(0).path("query").path("nodes").get(0).path("parameters").path("value").asText());
    }

    @Test void cancellationStopsBeforeFirstRequestOrBeforeAnyFollowingPage() {
        assertThrows(CancellationException.class, () -> client.collect("Q96LB1", () -> true));
        assertTrue(queries.isEmpty());
        assertThrows(CancellationException.class, () -> client.collect("Q96LB1", () -> !queries.isEmpty()));
        assertEquals(1, queries.size());
    }

    @Test void timeoutKeepsFailureAudit() {
        mode = "slow";
        config.setTimeout(Duration.ofMillis(100));
        SourceResult result = client.collect("Q96LB1");
        assertEquals(SourceStatus.FAILED, result.status());
        assertEquals(1, result.requests().size());
        assertNotNull(result.requests().get(0).retrievedAt());
        assertEquals(1, queries.size());
    }

    @Test @EnabledIfSystemProperty(named = "research.rcsb.live", matches = "true")
    void queriesOfficialSearchApiWithoutCallingAnyModel() {
        CollectionProperties live = new CollectionProperties();
        RcsbClient official = new RcsbClient(new OfficialApiHttpClient(live), live);
        SourceResult result = official.collect("Q96LB1");
        System.out.printf("RCSB live: status=%s total=%d collected=%d complete=%s requests=%d%n",
                result.status(), result.total(), result.records().size(), result.complete(), result.requests().size());
        assertEquals(SourceStatus.SUCCESS, result.status(), result.limitations().toString());
        assertTrue(result.complete(), result.limitations().toString());
        assertTrue(result.total() > 0);
        assertEquals(result.total(), result.records().size());
    }

    private void respond(HttpExchange exchange) throws IOException {
        JsonNode query = json.readTree(exchange.getRequestBody());
        queries.add(query);
        int start = query.path("request_options").path("paginate").path("start").asInt();
        if ("no-hits-204".equals(mode) || "later-204".equals(mode) && start > 0) {
            exchange.sendResponseHeaders(204, -1); exchange.close(); return;
        }
        if ("later-http-error".equals(mode) && start > 0) { send(exchange, 503, "private-server-error"); return; }
        if ("non-json".equals(mode)) { send(exchange, 200, "<html>not JSON</html>"); return; }
        if ("slow".equals(mode)) {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        var body = json.createObjectNode().put("query_id", "query-" + start).put("result_type", "entry").put("total_count", 3);
        var hits = body.putArray("result_set");
        if ("short-pages".equals(mode)) hits.addObject().put("identifier", "7VV" + (start + 5));
        else if (start == 0) {
            hits.addObject().put("identifier", "7VV5").put("score", 1.0).put("extra", "raw-search-hit");
            hits.addObject().put("identifier", "7VV6").put("score", 0.9);
        } else hits.addObject().put("identifier", "pdb_1000axyz").put("score", 0.8);
        switch (mode) {
            case "no-hits-200" -> { body.put("total_count", 0); hits.removeAll(); }
            case "wrong-type" -> body.put("result_type", "polymer_entity");
            case "invalid-id" -> ((ObjectNode) hits.get(0)).put("identifier", "AF-Q96LB1-F1");
            case "empty-page" -> hits.removeAll();
            case "missing-hits" -> body.remove("result_set");
            case "invalid-total" -> body.put("total_count", 1.5);
            case "negative-total" -> body.put("total_count", -1);
            case "changed-total" -> { if (start > 0) body.put("total_count", 4); }
            case "duplicate" -> { if (start > 0) ((ObjectNode) hits.get(0)).put("identifier", "7VV5"); }
            case "duplicate-alias" -> { if (start > 0) ((ObjectNode) hits.get(0)).put("identifier", "pdb_00007vv5"); }
        }
        send(exchange, 200, body.toString());
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
}
