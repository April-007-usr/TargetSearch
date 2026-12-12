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

class PdbeClientTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final CollectionProperties config = new CollectionProperties();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private PdbeClient client;
    private String mode = "success";

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(threads);
        server.createContext("/pdbe", this::respond);
        server.start();
        config.getEndpoints().put("pdbe", "http://127.0.0.1:" + server.getAddress().getPort() + "/pdbe");
        config.setTimeout(Duration.ofSeconds(2));
        client = new PdbeClient(new OfficialApiHttpClient(config), config);
    }

    @AfterEach void stop() { server.stop(0); threads.shutdownNow(); }

    @Test void collectsFourDatasetsAndRetainsOriginalDetailsWithIndependentAudit() {
        SourceResult result = client.collect(" 7VV6 ");
        assertEquals("pdbe", result.source());
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(result.complete());
        assertEquals(1, result.total());
        assertEquals(1, result.records().size());
        JsonNode record = result.records().get(0);
        assertEquals("7vv6", record.path("pdbId").asText());
        assertEquals("Electron Microscopy", record.path("summary").get(0).path("experimental_method").get(0).asText());
        assertEquals(3.3, record.path("experiment").get(0).path("resolution").asDouble());
        assertEquals("preserved", record.path("experiment").get(0).path("unknown_original_field").asText());
        assertEquals(2, record.path("ligandMonomers").size());
        assertEquals("6IB", record.path("ligandMonomers").get(1).path("chem_comp_id").asText());
        assertEquals("10.1038/s41586-021-04077-y", record.path("publications").get(0).path("doi").asText());
        assertEquals(4, requests.size());
        for (int i = 0; i < 4; i++) {
            RequestAudit audit = result.requests().get(i);
            assertEquals("GET", audit.method());
            assertEquals(200, audit.httpStatus());
            assertNotNull(audit.requestedAt());
            assertNotNull(audit.retrievedAt());
        }
        assertEquals(3, result.metadata().path("datasets").path("ligand_monomers").path("requestIndex").asInt());
    }

    @ParameterizedTest @ValueSource(strings = {"summary-404", "summary-empty"})
    void missingSummaryIsScopedNoHitsAndDoesNotQueryOtherDetails(String value) {
        mode = value;
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.NO_HITS, result.status());
        assertTrue(result.complete());
        assertEquals(0, result.total());
        assertTrue(result.records().isEmpty());
        assertEquals(1, requests.size());
        assertEquals("SKIPPED", result.metadata().path("datasets").path("experiment").path("status").asText());
    }

    @ParameterizedTest @ValueSource(strings = {"summary-500", "summary-wrong-key", "summary-wrong-shape", "summary-no-method"})
    void failedOrMalformedSummaryCannotBeTreatedAsAnEntryWithoutLigands(String value) {
        mode = value;
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.FAILED, result.status());
        assertFalse(result.complete());
        assertTrue(result.records().isEmpty());
        assertEquals(1, requests.size());
    }

    @Test void optional404OnlyMeansNoReturnedNonPolymerLigandsOrPublications() {
        mode = "optional-404";
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(result.complete());
        assertTrue(result.records().get(0).path("ligandMonomers").isEmpty());
        assertTrue(result.records().get(0).path("publications").isEmpty());
        assertEquals("NO_HITS", result.metadata().path("datasets").path("ligand_monomers").path("status").asText());
        assertEquals("NO_HITS", result.metadata().path("datasets").path("publications").path("status").asText());
        assertEquals(404, result.requests().get(2).httpStatus());
        assertTrue(result.limitations().stream().anyMatch(text -> text.contains("不能据此直接判定apo/holo")));
    }

    @ParameterizedTest @ValueSource(strings = {"ligands-404-with-count", "ligands-empty-with-count"})
    void contradictoryLigandAbsenceRemainsFailureRatherThanFalseApoEvidence(String value) {
        mode = value;
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.FAILED, result.status());
        assertFalse(result.complete());
        assertFalse(result.records().get(0).has("ligandMonomers"));
        assertTrue(result.records().get(0).has("publications"));
        assertEquals("FAILED", result.metadata().path("datasets").path("ligand_monomers").path("status").asText());
    }

    @ParameterizedTest @ValueSource(strings = {"experiment-503", "experiment-404", "experiment-wrong-shape", "ligands-503", "publications-wrong-shape"})
    void individualDetailFailureKeepsOtherSuccessfulDataAndDoesNotRetry(String value) {
        mode = value;
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.FAILED, result.status());
        assertFalse(result.complete());
        assertEquals(1, result.records().size());
        assertTrue(result.records().get(0).has("summary"));
        assertEquals(4, requests.size());
        assertFalse(result.toString().contains("private-server-error"));
        if (value.startsWith("experiment")) {
            assertFalse(result.records().get(0).has("experiment"));
            assertTrue(result.records().get(0).has("publications"));
        }
    }

    @Test void preservesMissingResolutionAndDoiWithoutInventingValues() {
        mode = "nmr-no-doi";
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(result.complete());
        JsonNode record = result.records().get(0);
        assertTrue(record.path("experiment").get(0).path("resolution").isNull());
        assertFalse(record.path("publications").get(0).has("doi"));
        assertTrue(result.limitations().stream().anyMatch(text -> text.contains("未提供DOI")));
    }

    @ParameterizedTest @ValueSource(strings = {"PDB_00007VV6", "7VV6"})
    void aliasesResolveToTheSameLegacyEntry(String id) {
        mode = "response-alias";
        SourceResult result = client.collect(id);
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertEquals("7vv6", result.metadata().path("pdbId").asText());
        assertTrue(requests.stream().allMatch(path -> path.endsWith("/7vv6")));
    }

    @Test void genuineExtendedIdsAreNotTruncated() {
        SourceResult result = client.collect("pdb_1000axyz");
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(requests.stream().allMatch(path -> path.endsWith("/pdb_1000axyz")));
    }

    @Test void invalidInputMakesNoRequests() {
        for (String id : new String[]{null, "", "Q96LB1", "7vv6/../../other", "AF-Q96LB1-F1", "7vv6_1"}) {
            assertEquals(SourceStatus.FAILED, client.collect(id).status());
        }
        assertTrue(requests.isEmpty());
    }

    @Test void cancellationStopsBeforeRequestOrBetweenDatasets() {
        assertThrows(CancellationException.class, () -> client.collect("7vv6", () -> true));
        assertTrue(requests.isEmpty());
        assertThrows(CancellationException.class, () -> client.collect("7vv6", () -> !requests.isEmpty()));
        assertEquals(1, requests.size());
    }

    @Test void timeoutRetainsSuccessfulPartsAndRequestAudit() {
        mode = "experiment-slow";
        config.setTimeout(Duration.ofMillis(100));
        SourceResult result = client.collect("7vv6");
        assertEquals(SourceStatus.FAILED, result.status());
        assertTrue(result.records().get(0).has("summary"));
        assertTrue(result.records().get(0).has("publications"));
        assertEquals(4, requests.size());
        assertEquals(0, result.requests().get(1).httpStatus());
        assertNotNull(result.requests().get(1).retrievedAt());
    }

    @Test @EnabledIfSystemProperty(named = "research.pdbe.live", matches = "true")
    void queriesOfficialPdbeDetailsWithoutCallingAnyModel() {
        CollectionProperties live = new CollectionProperties();
        PdbeClient official = new PdbeClient(new OfficialApiHttpClient(live), live);
        SourceResult result = official.collect("7vv6");
        System.out.printf("PDBe live: status=%s complete=%s entries=%d requests=%d%n",
                result.status(), result.complete(), result.records().size(), result.requests().size());
        assertEquals(SourceStatus.SUCCESS, result.status(), result.limitations().toString());
        assertTrue(result.complete());
        assertEquals(4, result.requests().size());
        JsonNode record = result.records().get(0);
        assertFalse(record.path("summary").isEmpty());
        assertFalse(record.path("experiment").isEmpty());
        assertTrue(record.path("publications").valueStream().anyMatch(p -> p.path("doi").isString()));

        SourceResult apo = official.collect("1ubq");
        assertEquals(SourceStatus.SUCCESS, apo.status(), apo.limitations().toString());
        assertEquals("NO_HITS", apo.metadata().path("datasets").path("ligand_monomers").path("status").asText());
    }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        requests.add(path);
        String[] segments = path.split("/");
        String part = segments[2], id = segments[3];
        if ("summary-404".equals(mode) && part.equals("summary")
                || "experiment-404".equals(mode) && part.equals("experiment")
                || "optional-404".equals(mode) && (part.equals("ligand_monomers") || part.equals("publications"))
                || "ligands-404-with-count".equals(mode) && part.equals("ligand_monomers")
                || "nmr-no-doi".equals(mode) && part.equals("ligand_monomers")) {
            send(exchange, 404, "{\"message\":\"Requested endpoint does not contain any data\"}"); return;
        }
        if ("summary-500".equals(mode) && part.equals("summary")
                || "experiment-503".equals(mode) && part.equals("experiment")
                || "ligands-503".equals(mode) && part.equals("ligand_monomers")) {
            send(exchange, 503, "private-server-error"); return;
        }
        if ("experiment-slow".equals(mode) && part.equals("experiment")) {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        var body = json.createObjectNode();
        String key = "response-alias".equals(mode) ? "pdb_00007vv6" : id;
        if ("summary-wrong-key".equals(mode) && part.equals("summary")) key = "1abc";
        var rows = body.putArray(key);
        switch (part) {
            case "summary" -> {
                var row = rows.addObject().put("title", "Structure summary");
                row.putArray("experimental_method").add("nmr-no-doi".equals(mode) ? "Solution NMR" : "Electron Microscopy");
                row.putObject("number_of_entities").put("ligand", List.of("optional-404", "nmr-no-doi").contains(mode) ? 0 : 2);
                if ("summary-empty".equals(mode)) rows.removeAll();
                if ("summary-no-method".equals(mode)) row.remove("experimental_method");
                if ("summary-wrong-shape".equals(mode)) body.set(key, json.createObjectNode());
            }
            case "experiment" -> {
                var row = rows.addObject().put("experimental_method", "Electron Microscopy").put("resolution", 3.3).put("unknown_original_field", "preserved");
                if ("nmr-no-doi".equals(mode)) row.put("experimental_method", "Solution NMR").putNull("resolution");
                if ("experiment-wrong-shape".equals(mode)) body.set(key, json.createObjectNode());
            }
            case "ligand_monomers" -> {
                rows.addObject().put("chem_comp_id", "CLR").put("chem_comp_name", "CHOLESTEROL");
                rows.addObject().put("chem_comp_id", "6IB");
                if ("ligands-empty-with-count".equals(mode)) rows.removeAll();
            }
            case "publications" -> {
                var row = rows.addObject().put("title", "Structure publication").put("pubmed_id", "34789875");
                if (!"nmr-no-doi".equals(mode)) row.put("doi", "10.1038/s41586-021-04077-y");
                if ("publications-wrong-shape".equals(mode)) body.set(key, json.createObjectNode());
            }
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
