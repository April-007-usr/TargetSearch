package com.targetsearch;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.service.IdentityCollectionService;
import com.targetsearch.service.StructureService;
import com.targetsearch.service.BiologyService;
import com.targetsearch.service.ResearchOrchestrator;
import com.targetsearch.service.TaskService;
import com.targetsearch.agents.StructureAgent;
import com.targetsearch.agents.BiologyAgent;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.task.*;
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
    private static volatile CountDownLatch structureAnalyzed = new CountDownLatch(1);
    private static volatile CountDownLatch firstSectionStarted = new CountDownLatch(1), secondSectionStarted = new CountDownLatch(1);
    @LocalServerPort int port;
    @Autowired CollectionProperties properties;
    @Autowired OfficialApiHttpClient api;
    @Autowired IdentityCollectionService identityService;
    @Autowired StructureService structureService;
    @Autowired StructureAgent structureAgent;
    @Autowired BiologyService biologyService;
    @Autowired BiologyAgent biologyAgent;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        for (String source : List.of("hgnc", "uniprot", "ensembl", "interpro", "open-targets", "gwas", "omim", "clinvar", "rcsb", "pdbe", "pubmed")) {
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
        structureAnalyzed = new CountDownLatch(1);
        firstSectionStarted = new CountDownLatch(1); secondSectionStarted = new CountDownLatch(1);
        properties.setMaxPages(2);
        properties.setTimeout(Duration.ofSeconds(2));
        properties.setGwasTimeout(Duration.ofSeconds(2));
        properties.setGwasBudget(Duration.ofSeconds(10));
        properties.setGwasMaxAttempts(2);
        properties.setOmimApiKey("");
    }
    @AfterAll static void stop() { SERVER.stop(0); THREADS.shutdownNow(); }

    @Test void orchestratesThreeRealBranchesAfterOneGateAndPersistsMergedEvidence() throws Exception {
        mode = "workflow";
        ConcurrentMap<String, TaskRepository.StoredTask> snapshots = new ConcurrentHashMap<>();
        ConcurrentMap<String, CollectionResult> results = new ConcurrentHashMap<>();
        TaskRepository repository = new TaskRepository() {
            public boolean create(ResearchTask task) { return snapshots.putIfAbsent(task.taskId(), new StoredTask(task, 1)) == null; }
            public Optional<StoredTask> findById(String id) { return Optional.ofNullable(snapshots.get(id)); }
            public Optional<CollectionResult> findResultById(String id) { return Optional.ofNullable(results.get(id)); }
            public synchronized UpdateResult compareAndSet(ResearchTask task, long version, CollectionResult result) {
                StoredTask previous = snapshots.get(task.taskId());
                if (previous == null) return UpdateResult.NOT_FOUND;
                if (previous.version() != version) return UpdateResult.VERSION_CONFLICT;
                snapshots.put(task.taskId(), new StoredTask(task, version + 1));
                if (result != null) results.put(task.taskId(), result);
                return UpdateResult.UPDATED;
            }
        };
        TaskService tasks = new TaskService(repository);
        ExecutorService workflow = new com.targetsearch.config.CollectionConfiguration().workflowExecutor(3, 8);
        ResearchOrchestrator orchestrator = new ResearchOrchestrator(tasks, identityService, structureService, structureAgent, biologyService, biologyAgent, workflow);
        try {
            var submission = orchestrator.submit("MRGPRX2");
            CollectionResult result = submission.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(TaskStatus.PARTIAL, tasks.getTask(submission.taskId()).status());
            assertEquals("COMPLETED", result.analysis().status(), result.analysis().sections().toString());
            assertEquals(9, result.analysis().sections().size());
            assertEquals(List.of("1.1", "1.2", "1.3", "2.1", "2.2", "2.3", "3.1", "3.2", "3.3"),
                    result.analysis().sections().stream().map(CollectionResult.SectionAnalysis::id).toList());
            assertEquals(14, result.sources().size());
            assertEquals(14, result.sources().stream().map(CollectionResult.SourceResult::source).distinct().count());
            assertEquals(1, calls("hgnc"));
            assertEquals(1, calls("uniprot"));
            assertEquals(1, calls("rcsb"));
            assertEquals(4, calls("pdbe"));
            assertEquals(5, calls("chat"));
            assertEquals(29, calls("pubmed")); // 25个年度查询、2页候选、2批详情（page-size=1）。
            assertEquals(NodeStatus.COMPLETED, tasks.getTask(submission.taskId()).nodes().stream().filter(n -> n.nodeId().equals("biology")).findFirst().orElseThrow().status());
            assertEquals(0, structureAnalyzed.getCount(), "结构分析完成后，ClinVar替身才允许返回，验证真实链路并行");
            assertTrue(result.analysis().answer().contains("[pdbe:1]"));
            assertTrue(result.analysis().answer().contains("[identity:verified]"));
            CollectionResult restored = JSON.readValue(JSON.writeValueAsString(tasks.getTaskResult(submission.taskId()).orElseThrow()), CollectionResult.class);
            assertEquals(result.analysis().answer(), restored.analysis().answer());
            assertEquals(14, restored.sources().size());
            assertTrue(restored.analysis().answer().contains("[pubmed:1]"));
        } finally {
            structureAnalyzed.countDown(); orchestrator.shutdown(); workflow.shutdownNow();
            assertTrue(workflow.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test void separatesIdentityGateAndReusesItWithoutRepeatedIdentityRequests() {
        var resolved = identityService.resolveIdentity("MRGPRX2", () -> false);
        assertNotNull(resolved.identity());
        assertEquals("Q96LB1", resolved.identity().uniprotAccession());
        assertEquals(1, calls("hgnc"));
        assertEquals(1, calls("uniprot"));
        assertEquals(0, calls("ensembl"));
        assertEquals(0, calls("chat"));

        var result = identityService.collectAfterIdentity("MRGPRX2", "split-identity-test", resolved, () -> false);
        assertEquals("split-identity-test", result.requestId());
        assertEquals(resolved.identity(), result.identity());
        assertEquals(9, result.sources().size());
        assertEquals(1, calls("hgnc"));
        assertEquals(1, calls("uniprot"));
        assertEquals(3, calls("chat"));
        assertEquals("COMPLETED", result.analysis().status());
        assertEquals(resolved.sources().get(0), result.sources().get(0));
        assertEquals(resolved.sources().get(1), result.sources().get(1));
    }

    @Test void firstTwoSectionsAnalyzeWhileClinvarAndGwasAreStillWaiting() throws Exception {
        mode = "early-sections";
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("COMPLETED", result.path("analysis").path("status").asText());
        assertEquals("SUCCESS", source(result, "clinvar").path("status").asText());
        assertEquals("SUCCESS", source(result, "gwas").path("status").asText());
        assertEquals(0, firstSectionStarted.getCount()); assertEquals(0, secondSectionStarted.getCount());
        assertEquals(3, calls("chat")); assertEquals(1, calls("hgnc")); assertEquals(1, calls("uniprot"));
        assertEquals(9, result.path("sources").size());
        assertEquals(List.of("1.1","1.2","1.3"), result.path("analysis").path("sections").valueStream().map(row -> row.path("id").asText()).toList());
    }

    @Test void failedIdentityGateStopsContinuationWithoutRetryingOrCallingModel() {
        var resolved = identityService.resolveIdentity("UNKNOWN", () -> false);
        assertNull(resolved.identity());
        int before = calls("hgnc");
        var result = identityService.collectAfterIdentity("UNKNOWN", "unresolved-split-test", resolved, () -> false);
        assertEquals("IDENTITY_UNRESOLVED", result.status());
        assertNull(result.analysis());
        assertEquals(before, calls("hgnc"));
        assertEquals(0, calls("uniprot"));
        assertEquals(0, calls("ensembl"));
        assertEquals(0, calls("chat"));
    }

    @Test void cancellationBetweenIdentityAndContinuationDoesNotStartAnyOtherSources() {
        var resolved = identityService.resolveIdentity("MRGPRX2", () -> false);
        assertNotNull(resolved.identity());
        assertThrows(CancellationException.class, () -> identityService.collectAfterIdentity(
                "MRGPRX2", "cancelled-split-test", resolved, () -> true));
        assertEquals(0, calls("ensembl"));
        assertEquals(0, calls("chat"));
    }

    @Test void verifiesIdentityThenCollectsAndGeneratesThreeIsolatedSections() throws Exception {
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals("Q96LB1", result.path("identity").path("uniprotAccession").asText());
        assertEquals(9, result.path("sources").size());
        for (String name : List.of("interpro", "open-targets", "gwas", "clinvar")) {
            JsonNode source = source(result, name);
            assertTrue(source.path("complete").asBoolean(), source.toString());
            assertEquals(2, source.path("records").size());
        }
        assertEquals("NOT_CONFIGURED", source(result, "omim").path("status").asText());
        assertEquals(1, source(result, "open-targets").path("metadata").path("smallMoleculeTractability").size());
        assertEquals(3, calls("chat"));
        assertEquals(3, result.path("analysis").path("sections").size());
        assertEquals(9, result.path("analysis").path("inputCoverage").size());
        assertEquals("COMPLETED", result.path("analysis").path("status").asText());
        assertEquals("methods:interpretation", result.path("analysis").path("interpretationGuide").path("evidenceId").asText());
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
        assertEquals(2, context("1.2").path("sources").size());
        assertEquals(2, source(context("1.2"), "open-targets-genetics").path("providedRecords").asInt());
        assertTrue(context("1.2").path("allowedEvidenceIds").toString().contains("open-targets-genetics:1"));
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
        assertEquals(2, calls("gwas"));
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

    @Test void geneticDetailsFailureKeepsAssociationSummaryAndNeverPretendsThereAreNoGeneticFindings() throws Exception {
        for (String value : List.of("genetics-page-failure", "genetics-mismatch", "genetics-outside-scope")) {
            mode = value;
            JsonNode result = collect("MRGPRX2", 200);
            assertEquals("SUCCESS", source(result, "open-targets").path("status").asText());
            assertEquals("FAILED", source(result, "open-targets-genetics").path("status").asText());
            assertEquals(0, source(context("1.2"), "open-targets-genetics").path("providedRecords").asInt());
            assertFalse(context("1.2").path("allowedEvidenceIds").toString().contains("open-targets-genetics:1"));
        }
        mode = "no-genetics";
        JsonNode result = collect("MRGPRX2", 200);
        assertEquals("NO_HITS", source(result, "open-targets-genetics").path("status").asText());
        assertEquals(0, source(result, "open-targets-genetics").path("total").asInt());
    }

    @Test void completeGeneticPagesStillDiscloseAnIncompleteAssociationDiseaseScope() throws Exception {
        mode = "genetics-one-known-disease";
        properties.setMaxPages(1);
        JsonNode genetics = source(collect("MRGPRX2", 200), "open-targets-genetics");
        assertEquals("SUCCESS", genetics.path("status").asText());
        assertEquals(1, genetics.path("total").asInt());
        assertEquals(1, genetics.path("records").size());
        assertFalse(genetics.path("complete").asBoolean());
        assertFalse(genetics.path("metadata").path("associationScopeComplete").asBoolean());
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
        var audit = new ArrayList<com.targetsearch.model.collection.CollectionResult.RequestAudit>();
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThrows(OfficialApiHttpClient.ApiFailure.class,
                () -> api.get(URI.create(base() + "/slow-body"), audit)));
        assertNotNull(audit.get(0).retrievedAt());
    }

    @Test void gwasTransientErrorsRetrySamePageWithAuditAndNoDuplicateRecords() throws Exception {
        for (String value : List.of("gwas-recover-503", "gwas-recover-429")) {
            mode = value;
            CALLS.clear();
            JsonNode result = collect("MRGPRX2", 200);
            JsonNode gwas = source(result, "gwas");
            assertEquals("SUCCESS", gwas.path("status").asText());
            assertEquals(2, gwas.path("records").size());
            assertEquals(3, calls("gwas"));
            assertEquals(3, gwas.path("requests").size());
            assertEquals(value.endsWith("503") ? 503 : 429, gwas.path("requests").get(0).path("httpStatus").asInt());
            assertEquals(gwas.path("requests").get(0).path("url"), gwas.path("requests").get(1).path("url"));
        }
    }

    @Test void gwasTimeoutRetriesWithinItsOwnBudget() throws Exception {
        mode = "gwas-timeout-once";
        properties.setGwasTimeout(Duration.ofMillis(100));
        JsonNode gwas = source(collect("MRGPRX2", 200), "gwas");
        assertEquals("SUCCESS", gwas.path("status").asText());
        assertEquals(0, gwas.path("requests").get(0).path("httpStatus").asInt());
        assertFalse(gwas.path("requests").get(0).path("retrievedAt").isNull());
        assertEquals(3, calls("gwas"));
    }

    @Test void gwasDoesNotRetryPermanentErrorsOrIgnoreLongRetryAfter() throws Exception {
        for (String value : List.of("gwas-bad-request", "gwas-long-retry-after")) {
            mode = value;
            CALLS.clear();
            JsonNode gwas = source(collect("MRGPRX2", 200), "gwas");
            assertEquals("FAILED", gwas.path("status").asText());
            assertEquals(1, calls("gwas"));
        }
    }

    @Test void modelFailureKeepsCollectedSourcesAndDoesNotRetry() throws Exception {
        mode = "model-error";
        JsonNode result = collect("MRGPRX2", 502);
        assertEquals("FAILED", result.path("analysis").path("status").asText());
        assertEquals(9, result.path("sources").size());
        assertEquals(2, source(result, "clinvar").path("records").size());
        assertEquals(3, calls("chat"));
        assertFalse(result.toString().contains("private-model-error"));
    }

    @Test void unprovidedReferencesAndTruncatedAnswersAreRejected() throws Exception {
        for (String value : List.of("bad-reference", "truncated-answer", "empty-answer", "methods-only-answer",
                "uncited-answer", "numeric-reference", "mixed-numeric-reference", "bad-grouped-reference")) {
            mode = value;
            CALLS.clear();
            JsonNode result = collect("MRGPRX2", 502);
            assertEquals("FAILED", result.path("analysis").path("status").asText());
            assertTrue(result.path("analysis").path("answer").asText().isEmpty());
            assertEquals(3, calls("chat"));
        }
    }

    @Test void normalizesUnambiguousReferenceFormattingWithoutWeakeningEvidenceWhitelist() throws Exception {
        for (String value : List.of("grouped-reference", "fullwidth-reference", "spaced-reference")) {
            mode = value;
            CALLS.clear();
            JsonNode result = collect("MRGPRX2", 200);
            assertEquals("COMPLETED", result.path("analysis").path("status").asText());
            String answer = result.path("analysis").path("answer").asText();
            assertTrue(answer.contains("[identity:verified]"));
            assertTrue(answer.contains("[hgnc:1]"));
            assertTrue(answer.contains("[open-targets:metadata]"));
            assertTrue(answer.contains("[omim:status]"));
            assertFalse(answer.contains("：" + "verified"));
            assertEquals(3, calls("chat"));
            for (JsonNode request : MODEL_REQUESTS.values()) {
                String user = request.path("messages").get(1).path("content").asText();
                assertTrue(user.contains("本小节允许的全部证据ID："));
                assertFalse(user.contains("{allowedEvidenceIds}"));
            }
        }
    }

    @Test void modelTimeoutIsSeparateFromCollectionStatus() throws Exception {
        mode = "model-timeout";
        JsonNode result = collect("MRGPRX2", 504);
        assertEquals("TIMED_OUT", result.path("analysis").path("status").asText());
        assertEquals("PARTIAL", result.path("status").asText());
        assertEquals(9, result.path("sources").size());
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
                JsonNode evidence = JSON.readTree(user.substring(user.indexOf("<collection_evidence>") + "<collection_evidence>".length(),
                        user.indexOf("</collection_evidence>")).strip());
                String section = evidence.path("sectionId").asText("");
                if (section.isEmpty() && evidence.has("toolAvailability")) section = "2";
                MODEL_REQUESTS.put(section, request);
                if ("3.2".equals(section)) assertTrue(calls("rcsb") > 0 && calls("pdbe") == 4);
                else if ("2".equals(section)) assertTrue(calls("pubmed") == 29, "第二步模型须等待文献采集结束");
                else if ("1.1".equals(section)) {
                    assertTrue(calls("ensembl") > 0 && calls("interpro") > 0, "1.1只等待自身来源"); firstSectionStarted.countDown();
                } else if ("1.2".equals(section)) {
                    assertTrue(calls("open-targets") > 0 && ("source-errors".equals(mode) || calls("genetic-evidence") > 0), "1.2等待关联与遗传证据"); secondSectionStarted.countDown();
                } else assertTrue(calls("gwas") > 0 && calls("clinvar") > 0, "1.3等待自身来源");
                if ("model-error".equals(mode) || "partial-model-error".equals(mode) && "1.2".equals(section)) { status = 503; body = "private-model-error"; }
                else {
                    if ("model-timeout".equals(mode)) {
                        try { Thread.sleep(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    String answer = "empty-answer".equals(mode) ? "" : "methods-only-answer".equals(mode)
                            ? "只有方法没有本靶点证据[methods:interpretation]。" : "bad-reference".equals(mode)
                            ? "错误引用[gwas:9999]" : "cross-section-reference".equals(mode) && "1.1".equals(section)
                            ? "不允许跨节引用[clinvar:1]" : "依据已核验身份完成分析[identity:verified]。" + ("1.3".equals(section) ? "OMIM状态需结合采集缺口阅读[omim:status]。" : "");
                    if ("uncited-answer".equals(mode)) answer = "分析正文没有附任何证据引用。";
                    if ("numeric-reference".equals(mode)) answer = "分析正文使用了纯数字引用[1]。";
                    if ("mixed-numeric-reference".equals(mode)) answer = "分析正文混入数字引用[1][identity:verified]。";
                    if ("bad-grouped-reference".equals(mode)) answer = "分析正文混入无效引用[identity:verified,unknown:999]。";
                    String localEvidence = "1.1".equals(section) ? "hgnc:1" : "1.2".equals(section) ? "open-targets:metadata" : "omim:status";
                    if ("grouped-reference".equals(mode)) answer = "分析正文保留两个来源[identity:verified, " + localEvidence + "]。";
                    if ("fullwidth-reference".equals(mode)) answer = "分析正文保留两个来源【identity：verified、" + localEvidence.replace(':', '：') + "】。";
                    if ("spaced-reference".equals(mode)) answer = "分析正文保留两个来源[ identity : verified ][ " + localEvidence.replace(":", " : ") + " ]。";
                    if ("3.2".equals(section)) { answer = "本次结构证据保留实验方法与配体线索[pdbe:1]。"; structureAnalyzed.countDown(); }
                    if ("2".equals(section)) answer = JSON.writeValueAsString(Map.of("2.1", "本次功能线索需核验[uniprot:1]。",
                            "2.2", "本次文献表型线索[pubmed:1]。", "2.3", "实际年度统计线索[pubmed-annual:1]。"));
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
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                if (request.path("query").asText().contains("TargetGeneticEvidence")) {
                    assertTrue(request.path("variables").path("diseases").isArray()
                            && !request.path("variables").path("diseases").isEmpty(), "Explicit disease scope is required");
                    CALLS.computeIfAbsent("genetic-evidence", key -> new AtomicInteger()).incrementAndGet();
                    int index = request.path("variables").path("index").asInt();
                    var response = JSON.createObjectNode();
                    if ("source-errors".equals(mode) || "genetics-page-failure".equals(mode) && index == 1)
                        response.putArray("errors").addObject().put("message", "sensitive-remote-error");
                    else {
                        var target = response.putObject("data").putObject("target").put("id", "ENSG00000183695").put("approvedSymbol", "MRGPRX2");
                        var evidence = target.putObject("evidences").put("count", "no-genetics".equals(mode) ? 0 : "genetics-one-known-disease".equals(mode) ? 1 : 2);
                        var rows = evidence.putArray("rows");
                        if (!"no-genetics".equals(mode)) {
                            var row = rows.addObject().put("id", "genetic-" + index).put("datasourceId", "gwas_credible_sets")
                                    .put("datatypeId", "genetic_association").put("score", 0.4).put("resourceScore", 0.4).put("studyId", "STUDY1");
                            row.putObject("target").put("id", "genetics-mismatch".equals(mode) ? "OTHER" : "ENSG00000183695");
                            row.putObject("disease").put("id", "genetics-outside-scope".equals(mode) ? "OUTSIDE" : "EFO1").put("name", "test phenotype");
                            row.putObject("credibleSet").put("credibleSetId", "credible-" + index).put("leadPValueMantissa", 2).put("leadPValueExponent", -10);
                        }
                    }
                    body = response.toString();
                } else body = "source-errors".equals(mode) ? "{\"errors\":[{\"message\":\"sensitive-remote-error\"}]}" : "{\"data\":{\"target\":{\"id\":\"ENSG00000183695\",\"approvedSymbol\":\"MRGPRX2\",\"tractability\":[{\"label\":\"Druggable Family\",\"modality\":\"SM\",\"value\":true}],\"associatedDiseases\":{\"count\":2,\"rows\":[{\"disease\":{\"id\":\"EFO1\",\"name\":\"test\"},\"score\":0.5,\"datasourceScores\":[{\"id\":\"gene_burden\",\"score\":0.1}]}]}}}}";
            }
            case "gwas" -> {
                if ("early-sections".equals(mode)) {
                    try { assertTrue(secondSectionStarted.await(1500, TimeUnit.MILLISECONDS), "1.2不能等待GWAS采集结束"); }
                    catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                }
                if ("gwas-timeout-once".equals(mode) && calls("gwas") == 1) {
                    try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                if ("source-errors".equals(mode) || "gwas-recover-503".equals(mode) && calls("gwas") == 1) { status = 503; body = "sensitive-remote-error"; }
                else if ("gwas-bad-request".equals(mode)) { status = 400; body = "invalid query"; }
                else if ("gwas-long-retry-after".equals(mode) || "gwas-recover-429".equals(mode) && calls("gwas") == 1) {
                    status = 429; body = "limited";
                    exchange.getResponseHeaders().set("Retry-After", "gwas-long-retry-after".equals(mode) ? "120" : "1");
                }
                else if ("no-hits".equals(mode)) body = "{\"page\":{\"totalElements\":0,\"totalPages\":0}}";
                else body = "{\"_embedded\":{\"associations\":[{\"association_id\":1,\"mapped_genes\":[\"MRGPRX2\"],\"p_value\":0.000001}]},\"page\":{\"totalElements\":2,\"totalPages\":2}}";
            }
            case "clinvar" -> {
                if ("early-sections".equals(mode)) {
                    try { assertTrue(firstSectionStarted.await(1500, TimeUnit.MILLISECONDS), "1.1不能等待ClinVar采集结束"); }
                    catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                }
                if ("workflow".equals(mode)) {
                    try { assertTrue(structureAnalyzed.await(4, TimeUnit.SECONDS), "结构分支不应等待第一步结束"); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                if ("no-hits".equals(mode)) body = "{\"esearchresult\":{\"count\":\"0\",\"idlist\":[],\"errorlist\":{\"phrasesnotfound\":[\"MRGPRX2\"],\"fieldsnotfound\":[]}}}";
                else if ("bad-clinvar-field".equals(mode)) body = "{\"esearchresult\":{\"count\":\"0\",\"idlist\":[],\"errorlist\":{\"fieldsnotfound\":[\"bad-field\"]}}}";
                else if (path.endsWith("esearch.fcgi")) body = "{\"esearchresult\":{\"count\":\"2\",\"idlist\":[\"" + (query.contains("retstart=1") ? "102" : "101") + "\"]}}";
                else body = "{\"result\":{\"101\":{\"uid\":\"101\",\"genes\":[{\"symbol\":\"MRGPRX2\"}]},\"102\":{\"uid\":\"102\",\"genes\":[{\"symbol\":\"MRGPRX2\"}]}}}";
            }
            case "pubmed" -> {
                if (path.endsWith("esearch.fcgi")) body = query.contains("retmax=0")
                        ? "{\"esearchresult\":{\"count\":\"3\",\"idlist\":[]}}"
                        : "{\"esearchresult\":{\"count\":\"2\",\"idlist\":[\"" + (query.contains("retstart=1") ? "202" : "201") + "\"]}}";
                else body = "<PubmedArticleSet><PubmedArticle><MedlineCitation><PMID>" + (query.contains("id=202") ? "202" : "201")
                        + "</PMID><Article><ArticleTitle>MRGPRX2 biology</ArticleTitle><Abstract><AbstractText>Actual phenotype evidence</AbstractText></Abstract></Article></MedlineCitation></PubmedArticle></PubmedArticleSet>";
            }
            case "rcsb" -> body = "{\"result_type\":\"entry\",\"total_count\":1,\"result_set\":[{\"identifier\":\"7VV6\"}]}";
            case "pdbe" -> {
                String part = path.split("/")[2];
                var response = JSON.createObjectNode();
                var rows = response.putArray("7vv6");
                switch (part) {
                    case "summary" -> rows.addObject().put("title", "Local structure fixture").putArray("experimental_method").add("Electron Microscopy");
                    case "experiment" -> rows.addObject().put("resolution", 3.3);
                    case "ligand_monomers" -> rows.addObject().put("chem_comp_id", "6IB");
                    case "publications" -> rows.addObject().put("doi", "fixture-doi");
                    default -> throw new IOException("Unexpected structure fixture path");
                }
                body = response.toString();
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
