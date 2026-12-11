package com.targetsearch;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.config.CollectionProperties;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IdentityCollectionIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ExecutorService THREADS = Executors.newCachedThreadPool();
    private static final ConcurrentMap<String, AtomicInteger> CALLS = new ConcurrentHashMap<>();
    private static volatile String mode = "success";
    private static volatile String omimKey = "";
    private static final ConcurrentMap<String, JsonNode> MODEL_REQUESTS = new ConcurrentHashMap<>();
    private static final HttpServer SERVER = server();
    @LocalServerPort int port;
    @Autowired CollectionProperties properties;
    @Autowired OfficialApiHttpClient api;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        for (String source : List.of("hgnc", "uniprot", "ensembl", "interpro", "open-targets", "gwas", "omim", "clinvar")) {
            registry.add("research.collection.endpoints." + source, () -> base() + "/" + source);
        }
        registry.add("research.collection.page-size", () -> 1);
        registry.add("research.collection.max-pages", () -> 2);
        registry.add("research.collection.timeout", () -> "2s");
        registry.add("research.collection.omim-api-key", () -> "");
        registry.add("spring.ai.deepseek.api-key", () -> "test-key");
        registry.add("spring.ai.deepseek.base-url", IdentityCollectionIntegrationTest::base);
        registry.add("spring.ai.deepseek.chat.model", () -> "test-model");
        registry.add("spring.http.clients.read-timeout", () -> "500ms");
    }

    @BeforeEach void reset() {
        mode = "success";
        omimKey = "";
        CALLS.clear();
        MODEL_REQUESTS.clear();
        properties.setMaxPages(2);
        properties.setTimeout(Duration.ofSeconds(2));
        properties.setOmimApiKey("");
    }
    @AfterAll static void stop() { SERVER.stop(0); THREADS.shutdownNow(); }

    @Test void verifiesIdentityThenCollectsAndGeneratesThreeIsolatedSections() throws Exception {
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals("Q96LB1", result.path("identity").path("uniprotAccession").asText());
        assertEquals(8, result.path("sources").size());
        for (String name : List.of("interpro", "open-targets", "gwas", "clinvar")) {
            JsonNode source = source(result, name);
            assertTrue(source.path("complete").asBoolean(), source.toString());
            assertEquals(2, source.path("records").size());
        }
        assertEquals("NOT_CONFIGURED", source(result, "omim").path("status").asText());
        assertEquals(1, source(result, "open-targets").path("metadata").path("smallMoleculeTractability").size());
        assertEquals(3, calls("chat"));
        assertEquals(3, result.path("analysis").path("sections").size());
        assertEquals(8, result.path("analysis").path("inputCoverage").size());
        assertEquals("COMPLETED", result.path("analysis").path("status").asText());
        assertTrue(result.path("analysis").path("answer").asText().contains("identity:verified"));
        JsonNode context = context();
        assertEquals("MRGPRX2", context.path("identity").path("symbol").asText());
        assertEquals("NOT_CONFIGURED", source(context, "omim").path("status").asText());
        assertEquals("omim:status", source(context, "omim").path("statusEvidenceId").asText());
        assertTrue(context.path("allowedEvidenceIds").toString().contains("omim:status"));
        String framework = new ClassPathResource("prompts/first_targetIndentity/chapter-framework.txt")
                .getContentAsString(StandardCharsets.UTF_8).strip();
        for (JsonNode request : MODEL_REQUESTS.values()) {
            assertFalse(request.hasNonNull("tools"));
            assertEquals(2000, request.path("max_tokens").asInt());
            assertEquals("test-model", request.path("model").asText());
            assertEquals("disabled", request.path("thinking").path("type").asText());
            String userPrompt = request.path("messages").get(1).path("content").asText();
            String submittedFramework = userPrompt.substring(userPrompt.indexOf("<chapter_framework>")
                    + "<chapter_framework>".length(), userPrompt.indexOf("</chapter_framework>")).strip();
            assertEquals(framework.replace("\r\n", "\n"), submittedFramework.replace("\r\n", "\n"));
            assertFalse(userPrompt.contains("{chapterFramework}"));
        }
        assertEquals(4, context("1.1").path("sources").size());
        assertEquals(1, source(context("1.1"), "uniprot").path("providedRecords").asInt());
        assertEquals(1, context("1.2").path("sources").size());
        assertEquals(3, context("1.3").path("sources").size());
        assertFalse(context("1.1").path("allowedEvidenceIds").toString().contains("clinvar:"));
        assertEquals(0, calls("omim"));
    }

    @Test void aliasResolvesButAmbiguousAliasStopsDownstreamCollection() throws Exception {
        JsonNode result = collect("mrgx2", 200);
        assertEquals("MRGPRX2", result.path("identity").path("symbol").asText());
        mode = "ambiguous";
        CALLS.clear();
        JsonNode ambiguous = collect("MRGX2", 422);
        assertTrue(ambiguous.path("identity").isNull());
        assertEquals(0, calls("uniprot"));
        assertEquals(0, calls("gwas"));
        assertEquals(0, calls("chat"));
    }

    @Test void mismatchingSpeciesOrAccessionStopsDownstreamCollection() throws Exception {
        for (String value : List.of("wrong-species", "wrong-accession")) {
            mode = value;
            CALLS.clear();
            JsonNode result = collect("MRGPRX2", 422);
            assertEquals("IDENTITY_UNRESOLVED", result.path("status").asText());
            assertEquals(0, calls("gwas"));
            assertEquals(0, calls("open-targets"));
            assertEquals(0, calls("chat"));
        }
    }

    @Test void unknownGeneIsNoHitsAndDoesNotTriggerOtherSources() throws Exception {
        JsonNode result = collect("UNKNOWN", 422);
        assertEquals("NO_HITS", source(result, "hgnc").path("status").asText());
        assertEquals(0, calls("uniprot"));
        assertEquals(0, calls("gwas"));
        assertEquals(0, calls("chat"));
    }

    @Test void pageLimitIsExplicitAndKeepsFetchedRecords() throws Exception {
        properties.setMaxPages(1);
        JsonNode result = collect("MRGPRX2", 200);
        for (String name : List.of("interpro", "open-targets", "gwas", "clinvar")) {
            assertFalse(source(result, name).path("complete").asBoolean());
            assertEquals(1, source(result, name).path("records").size());
        }
    }

    @Test void failuresAreNotNoHitsAndOtherSourcesRemainAvailable() throws Exception {
        mode = "source-errors";
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("FAILED", source(result, "gwas").path("status").asText());
        assertEquals("FAILED", source(result, "open-targets").path("status").asText());
        assertEquals("SUCCESS", source(result, "ensembl").path("status").asText());
        assertEquals(1, calls("gwas"));
        assertFalse(result.toString().contains("sensitive-remote-error"));
        assertEquals(0, source(context(), "gwas").path("records").size());
    }

    @Test void rejectsPaginationOutsideOfficialEndpoint() throws Exception {
        mode = "unsafe-next";
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("FAILED", source(result, "interpro").path("status").asText());
        assertEquals(1, calls("interpro"));
        assertEquals(1, source(result, "interpro").path("records").size());
    }

    @Test void omimSecretIsSentInHeaderAndNeverReturnedInAudit() throws Exception {
        properties.setOmimApiKey("private-test-omim-key");
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("COLLECTED", result.path("status").asText());
        assertEquals("private-test-omim-key", omimKey);
        assertFalse(result.toString().contains("private-test-omim-key"));
    }

    @Test void malformedInputDoesNotReachSources() throws Exception {
        collect("MRGPRX2 OR BRCA1", 400);
        assertTrue(CALLS.isEmpty());
    }

    @Test void emptyOfficialResultsRemainDistinctFromQueryErrors() throws Exception {
        mode = "no-hits";
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("NO_HITS", source(result, "gwas").path("status").asText());
        assertEquals("NO_HITS", source(result, "clinvar").path("status").asText());
        assertTrue(source(result, "clinvar").path("complete").asBoolean());
        mode = "bad-clinvar-field";
        result = collect("MRGPRX2", 200);
        assertEquals("FAILED", source(result, "clinvar").path("status").asText());
    }

    @Test void timeoutAlsoCoversSlowResponseBody() {
        properties.setTimeout(Duration.ofMillis(150));
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThrows(OfficialApiHttpClient.ApiFailure.class,
                () -> api.get(URI.create(base() + "/slow-body"), new ArrayList<>())));
    }

    @Test void modelFailureKeepsCollectedSourcesAndDoesNotRetry() throws Exception {
        mode = "model-error";
        JsonNode result = collect("MRGPRX2", 502);
        assertEquals("FAILED", result.path("analysis").path("status").asText());
        assertEquals(8, result.path("sources").size());
        assertEquals(2, source(result, "clinvar").path("records").size());
        assertEquals(3, calls("chat"));
        assertFalse(result.toString().contains("private-model-error"));
    }

    @Test void unprovidedReferencesAndTruncatedAnswersAreRejected() throws Exception {
        for (String value : List.of("bad-reference", "truncated-answer", "empty-answer")) {
            mode = value;
            CALLS.clear();
            JsonNode result = collect("MRGPRX2", 502);
            assertEquals("FAILED", result.path("analysis").path("status").asText());
            assertTrue(result.path("analysis").path("answer").asText().isEmpty());
            assertEquals(3, calls("chat"));
        }
    }

    @Test void modelTimeoutIsSeparateFromCollectionStatus() throws Exception {
        mode = "model-timeout";
        JsonNode result = collect("MRGPRX2", 504);
        assertEquals("TIMED_OUT", result.path("analysis").path("status").asText());
        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals(8, result.path("sources").size());
        assertEquals(3, calls("chat"));
    }

    @Test void overlongFreeTextIsReducedWhileCoreRecordsAndStatisticsAreProvided() throws Exception {
        mode = "large-record";
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals(2, source(result, "clinvar").path("records").size());
        assertEquals(2, source(context(), "clinvar").path("providedRecords").asInt());
        assertEquals(2, source(context(), "clinvar").path("summarizedRecords").asInt());
        assertTrue(source(context(), "clinvar").path("modelInputLimited").asBoolean());
        assertTrue(source(context(), "clinvar").path("records").get(0).path("data").has("projectionLimits"));
        assertFalse(MODEL_REQUESTS.toString().contains("X".repeat(601)));
    }

    @Test void oneSectionFailureKeepsOtherSectionsAndCannotUseAnotherSectionsReferences() throws Exception {
        mode = "partial-model-error";
        JsonNode result = collect("MRGPRX2", 502);
        assertEquals("FAILED", result.path("analysis").path("status").asText());
        assertFalse(result.path("analysis").path("answer").asText().isBlank());
        assertEquals("COMPLETED", result.path("analysis").path("sections").get(0).path("status").asText());
        assertEquals("FAILED", result.path("analysis").path("sections").get(1).path("status").asText());
        assertEquals("COMPLETED", result.path("analysis").path("sections").get(2).path("status").asText());
        assertEquals(3, calls("chat"));
        mode = "cross-section-reference";
        MODEL_REQUESTS.clear();
        result = collect("MRGPRX2", 502);
        assertTrue(result.path("analysis").path("sections").get(0).path("message").asText().contains("clinvar:1"));
    }

    private static JsonNode context() {
        return context("1.3");
    }
    private static JsonNode context(String section) {
        String user = MODEL_REQUESTS.get(section).path("messages").get(1).path("content").asText();
        String evidence = user.substring(user.indexOf("<collection_evidence>") + "<collection_evidence>".length(),
                user.indexOf("</collection_evidence>")).trim();
        return JSON.readTree(evidence);
    }

    private JsonNode collect(String target, int expected) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/research/identity/collect"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                        JSON.writeValueAsString(Map.of("target", target)))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }
    private static JsonNode source(JsonNode result, String name) {
        for (JsonNode source : result.path("sources")) if (name.equals(source.path("source").asText())) return source;
        throw new AssertionError("Missing source " + name);
    }
    private static int calls(String name) { return CALLS.getOrDefault(name, new AtomicInteger()).get(); }
    private static String base() { return "http://127.0.0.1:" + SERVER.getAddress().getPort(); }

    private static HttpServer server() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(THREADS);
            server.createContext("/", IdentityCollectionIntegrationTest::respond);
            server.start();
            return server;
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = Objects.toString(exchange.getRequestURI().getQuery(), "");
        String name = path.split("/")[1];
        CALLS.computeIfAbsent(name, key -> new AtomicInteger()).incrementAndGet();
        String body;
        int status = 200;
        String gene = "{\"symbol\":\"MRGPRX2\",\"status\":\"Approved\",\"hgnc_id\":\"HGNC:17983\",\"ensembl_gene_id\":\"ENSG00000183695\",\"uniprot_ids\":[\"Q96LB1\"],\"alias_symbol\":[\"MRGX2\"]}";
        switch (name) {
            case "chat" -> {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                String user = request.path("messages").get(1).path("content").asText();
                String section = JSON.readTree(user.substring(user.indexOf("<collection_evidence>") + "<collection_evidence>".length(),
                        user.indexOf("</collection_evidence>")).strip()).path("sectionId").asText();
                MODEL_REQUESTS.put(section, request);
                assertTrue(calls("ensembl") > 0 && calls("interpro") > 0 && calls("gwas") > 0 && calls("clinvar") > 0,
                        "Model must run after official collection");
                if ("model-error".equals(mode) || "partial-model-error".equals(mode) && "1.2".equals(section)) { status = 503; body = "private-model-error"; }
                else {
                    if ("model-timeout".equals(mode)) {
                        try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    String answer = "empty-answer".equals(mode) ? "" : "bad-reference".equals(mode)
                            ? "错误引用[gwas:9999]" : "cross-section-reference".equals(mode) && "1.1".equals(section)
                            ? "不允许跨节引用[clinvar:1]" : "依据已核验身份完成分析[identity:verified]。" + ("1.3".equals(section) ? "OMIM状态需结合采集缺口阅读[omim:status]。" : "");
                    String finish = "truncated-answer".equals(mode) ? "length" : "stop";
                    body = JSON.writeValueAsString(Map.of("id", "analysis-completion", "object", "chat.completion", "created", 1,
                            "model", "test-model", "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", answer), "finish_reason", finish))));
                }
            }
            case "hgnc" -> {
                if (path.endsWith("UNKNOWN") || path.endsWith("/fetch/symbol/MRGX2")) body = "{\"response\":{\"numFound\":0,\"docs\":[]}}";
                else if ("ambiguous".equals(mode)) body = "{\"response\":{\"numFound\":2,\"docs\":[" + gene + "," + gene.replace("MRGPRX2", "OTHER") + "]}}";
                else body = "{\"response\":{\"numFound\":1,\"docs\":[" + gene + "]}}";
            }
            case "uniprot" -> body = "{\"results\":[{\"primaryAccession\":\"" + ("wrong-accession".equals(mode) ? "P00000" : "Q96LB1")
                    + "\",\"entryType\":\"UniProtKB reviewed (Swiss-Prot)\",\"organism\":{\"taxonId\":" + ("wrong-species".equals(mode) ? 10090 : 9606)
                    + "},\"genes\":[{\"geneName\":{\"value\":\"MRGPRX2\"}}],\"entryAudit\":{\"entryVersion\":1}}]}";
            case "ensembl" -> body = "{\"id\":\"ENSG00000183695\",\"display_name\":\"MRGPRX2\",\"species\":\"homo_sapiens\",\"start\":100,\"end\":200,\"assembly_name\":\"GRCh38\"}";
            case "interpro" -> body = "{\"count\":2,\"next\":" + (query.contains("page=2") ? "null" : "\"" + ("unsafe-next".equals(mode) ? "https://example.invalid/steal" : "?page=2&page_size=1") + "\"") + ",\"results\":[{\"metadata\":{\"accession\":\"IPR1\",\"type\":\"domain\"}}]}";
            case "open-targets" -> {
                exchange.getRequestBody().readAllBytes();
                body = "source-errors".equals(mode) ? "{\"errors\":[{\"message\":\"sensitive-remote-error\"}]}" : "{\"data\":{\"target\":{\"id\":\"ENSG00000183695\",\"approvedSymbol\":\"MRGPRX2\",\"tractability\":[{\"label\":\"Druggable Family\",\"modality\":\"SM\",\"value\":true}],\"associatedDiseases\":{\"count\":2,\"rows\":[{\"disease\":{\"id\":\"EFO1\",\"name\":\"test\"},\"score\":0.5,\"datasourceScores\":[{\"id\":\"gene_burden\",\"score\":0.1}]}]}}}}";
            }
            case "gwas" -> {
                if ("source-errors".equals(mode)) { status = 503; body = "sensitive-remote-error"; }
                else if ("no-hits".equals(mode)) body = "{\"page\":{\"totalElements\":0,\"totalPages\":0}}";
                else body = "{\"_embedded\":{\"associations\":[{\"association_id\":1,\"mapped_genes\":[\"MRGPRX2\"],\"p_value\":0.000001}]},\"page\":{\"totalElements\":2,\"totalPages\":2}}";
            }
            case "clinvar" -> {
                if ("no-hits".equals(mode)) body = "{\"esearchresult\":{\"count\":\"0\",\"idlist\":[],\"errorlist\":{\"phrasesnotfound\":[\"MRGPRX2\"],\"fieldsnotfound\":[]}}}";
                else if ("bad-clinvar-field".equals(mode)) body = "{\"esearchresult\":{\"count\":\"0\",\"idlist\":[],\"errorlist\":{\"fieldsnotfound\":[\"bad-field\"]}}}";
                else if (path.endsWith("esearch.fcgi")) body = "{\"esearchresult\":{\"count\":\"2\",\"idlist\":[\"" + (query.contains("retstart=1") ? "102" : "101") + "\"]}}";
                else body = "{\"result\":{\"101\":{\"uid\":\"101\",\"genes\":[{\"symbol\":\"MRGPRX2\"}]},\"102\":{\"uid\":\"102\",\"genes\":[{\"symbol\":\"MRGPRX2\"}]}}}";
            }
            case "omim" -> {
                omimKey = exchange.getRequestHeaders().getFirst("apiKey");
                body = "{\"omim\":{\"searchResponse\":{\"totalResults\":1,\"entryList\":[{\"entry\":{\"mimNumber\":1,\"geneMap\":{\"approvedGeneSymbol\":\"MRGPRX2\"}}}]}}}";
            }
            case "slow-body" -> {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write("{".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                try { exchange.getResponseBody().write("}".getBytes(StandardCharsets.UTF_8)); } finally { exchange.close(); }
                return;
            }
            default -> { status = 404; body = "{}"; }
        }
        if ("large-record".equals(mode) && path.endsWith("esummary.fcgi")) {
            JsonNode expanded = JSON.readTree(body);
            ((tools.jackson.databind.node.ObjectNode) expanded.path("result").path("101")).put("title", "X".repeat(13_000));
            ((tools.jackson.databind.node.ObjectNode) expanded.path("result").path("102")).put("title", "X".repeat(13_000));
            body = expanded.toString();
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try { exchange.getResponseBody().write(bytes); } finally { exchange.close(); }
    }
}
