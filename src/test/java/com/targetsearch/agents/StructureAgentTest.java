package com.targetsearch.agents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.client.RcsbClient;
import com.targetsearch.client.PdbeClient;
import com.targetsearch.service.StructureService;
import com.targetsearch.tools.StructureToolExecutor;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class StructureAgentTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ExecutorService HTTP_THREADS = Executors.newFixedThreadPool(3);
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicReference<JsonNode> REQUEST = new AtomicReference<>();
    private static final AtomicInteger API_CALLS = new AtomicInteger();
    private static volatile CountDownLatch modelEntered = new CountDownLatch(1), modelRelease = new CountDownLatch(1);
    private static final HttpServer SERVER = server();
    private static volatile String mode = "success";
    @Autowired StructureAgent agent;
    @Autowired ChatClient.Builder builder;
    @Autowired StructureToolExecutor structureTools;
    private final List<ExecutorService> pools = new ArrayList<>();
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606,
            "Homo sapiens", true, List.of("MRGX2"));

    @DynamicPropertySource static void config(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.deepseek.api-key", () -> "local-test-key");
        registry.add("spring.ai.deepseek.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
        registry.add("spring.ai.deepseek.chat.model", () -> "structure-test-model");
        registry.add("spring.ai.retry.max-attempts", () -> 0);
        registry.add("spring.http.clients.read-timeout", () -> "500ms");
        registry.add("research.collection.endpoints.rcsb", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/rcsb");
        registry.add("research.collection.endpoints.pdbe", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/pdbe");
    }

    @BeforeEach void reset() {
        mode = "success"; CALLS.set(0); REQUEST.set(null); API_CALLS.set(0);
        modelEntered = new CountDownLatch(1); modelRelease = new CountDownLatch(1);
    }
    @AfterEach void stopPools() throws Exception {
        pools.forEach(ExecutorService::shutdownNow);
        for (ExecutorService pool : pools) assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
    }
    @AfterAll static void stopServer() throws Exception {
        SERVER.stop(0);
        HTTP_THREADS.shutdownNow();
        assertTrue(HTTP_THREADS.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test void generatesDeterministicTableAndOneModelSectionFromSnapshot() {
        List<SourceResult> sources = sources(true, SourceStatus.SUCCESS, 2, 2);
        CollectionResult collected = new CollectionResult("task-structure", "MRGPRX2", "COLLECTED", identity,
                10, "采集完成", sources, List.of(), null);
        String original = JSON.writeValueAsString(collected);
        Analysis result = agent.analyze(collected);
        assertEquals("COMPLETED", result.status(), result.message());
        assertEquals(1, CALLS.get());
        assertEquals(3, result.sections().size());
        assertEquals(List.of("3.1", "3.2", "3.3"), result.sections().stream().map(SectionAnalysis::id).toList());
        assertTrue(result.answer().startsWith("第三章 PDB 结构实查"));
        String table = result.sections().get(0).answer();
        assertTrue(table.contains("7VV6[rcsb:1][pdbe:1]"));
        assertTrue(table.contains("7VV5[rcsb:2][pdbe:2]"));
        assertTrue(table.contains("3.3"));
        assertTrue(table.contains("6IB"));
        assertTrue(table.contains("fixture-doi-7vv6"));
        assertTrue(result.sections().get(1).answer().contains("[pdbe:1]"));
        assertTrue(result.sections().get(2).answer().contains("尚不触发"));
        assertTrue(result.answer().contains("3.3 预测模型与同源结构替代"));
        assertEquals(original, JSON.writeValueAsString(collected), "分析不能修改采集快照");
        JsonNode request = REQUEST.get();
        assertEquals("structure-test-model", request.path("model").asText());
        assertEquals(2200, request.path("max_tokens").asInt());
        assertEquals(List.of("search_experimental_structures", "get_pdb_details"), request.path("tools")
                .valueStream().map(tool -> tool.path("function").path("name").asText()).toList());
        assertTrue(request.path("tools").get(0).path("function").path("parameters").isObject());
        assertTrue(context().path("toolAvailability").path("unavailable").toString().contains("search_structure_sources"));
        assertEquals("3.2", context().path("sectionId").asText());
        assertEquals("methods:interpretation", result.interpretationGuide().path("evidenceId").asText());
    }

    @Test void overallFailedPdbeStillProvidesOnlySuccessfulPartsAndPreservesMissingParts() {
        List<SourceResult> sources = sources(false, SourceStatus.FAILED, 3, 2);
        SourceResult pdbe = sources.get(1);
        var entry = (ObjectNode) pdbe.metadata().path("entries").get(0);
        ((ObjectNode) entry.path("metadata").path("datasets").path("experiment")).put("status", "FAILED").put("complete", false);
        // 模拟损坏/遗留字段：接口失败时，即使原始字段仍存在也不能送入模型。
        ((ObjectNode) pdbe.records().get(0)).putArray("experiment").addObject().put("resolution", 0);
        Analysis result = agent.analyze("partial", identity, sources);
        assertEquals("COMPLETED", result.status());
        JsonNode input = source(context(), "pdbe");
        assertEquals("FAILED", input.path("status").asText());
        assertEquals(2, input.path("records").size());
        JsonNode first = input.path("records").get(0).path("data");
        assertTrue(first.path("summary").isArray());
        assertFalse(first.has("experiment"));
        assertEquals("FAILED", first.path("datasets").path("experiment").path("status").asText());
        assertTrue(result.sections().get(0).answer().contains("尚未完整获取"));
        assertFalse(result.sections().get(0).answer().contains(" | 0 | "));
    }

    @Test void executesModelSelectedToolAndContinuesWithToolResponseAndDynamicCitation() {
        mode = "tool-cache";
        List<SourceResult> sources = sources(true, SourceStatus.SUCCESS, 1, 1);
        String before = JSON.writeValueAsString(sources);
        Analysis result = agent.analyze("tool-loop", identity, sources);
        assertEquals("COMPLETED", result.status(), result.sections().get(1).message());
        assertEquals(2, CALLS.get());
        assertEquals(0, API_CALLS.get(), "完整已采集详情直接复用");
        assertTrue(result.sections().get(1).answer().contains("[structure-tools:1]"));
        assertEquals(1, result.toolSources().size());
        JsonNode trace = result.toolSources().get(0).records().get(0);
        assertEquals("get_pdb_details", trace.path("toolName").asText());
        assertTrue(trace.path("cached").asBoolean());
        assertEquals("7vv6", trace.path("result").path("records").get(0).path("pdbId").asText());
        JsonNode response = lastToolResponse();
        assertEquals("structure-tools:1", response.path("evidenceId").asText());
        assertFalse(response.path("result").has("requests"));
        assertFalse(response.toString().contains("secret-token"));
        assertTrue(result.inputCoverage().stream().anyMatch(c -> c.source().equals("structure-tools")));
        assertEquals(before, JSON.writeValueAsString(sources));
    }

    @Test void executesFreshPdbeCallThroughSourcePoolWhenDetailIsNotInSnapshot() {
        mode = "tool-fresh";
        Analysis result = agent.analyze("fresh-details", identity, List.of(sources(true, SourceStatus.SUCCESS, 1, 1).get(0)));
        assertEquals("COMPLETED", result.status(), result.sections().get(1).message());
        assertEquals(2, CALLS.get());
        assertEquals(4, API_CALLS.get());
        JsonNode trace = result.toolSources().get(0).records().get(0);
        assertFalse(trace.path("cached").asBoolean());
        assertEquals(4, trace.path("result").path("requests").size());
    }

    @Test void supportsMoreThanOneToolRoundWithStablePerCallEvidenceIds() {
        mode = "tool-two";
        Analysis result = agent.analyze("two-rounds", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("COMPLETED", result.status(), result.sections().get(1).message());
        assertEquals(3, CALLS.get());
        assertEquals(List.of("structure-tools:1", "structure-tools:2"), result.toolSources().get(0).records()
                .stream().map(row -> row.path("evidenceId").asText()).toList());
        assertEquals(0, API_CALLS.get());
    }

    @ParameterizedTest @ValueSource(strings = {"tool-invalid", "tool-wrong-identity", "tool-malformed"})
    void returnsInvalidCallsAsFailuresWithoutExternalRequests(String value) {
        mode = value;
        Analysis result = agent.analyze("invalid-tool", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("COMPLETED", result.status(), result.sections().get(1).message());
        assertEquals(0, API_CALLS.get());
        assertEquals(SourceStatus.FAILED, result.toolSources().get(0).status());
        assertEquals("FAILED", lastToolResponse().path("status").asText());
        assertTrue(result.toolSources().get(0).records().get(0).path("arguments").isEmpty());
    }

    @Test void stopsRepeatedModelToolCallsAtConfiguredLimit() {
        mode = "tool-limit";
        Analysis result = agent.analyze("tool-limit", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("FAILED", result.status());
        assertEquals(6, result.toolSources().get(0).records().size());
        assertTrue(CALLS.get() <= 7);
        assertTrue(result.sections().get(1).message().contains("上限"), result.sections().get(1).message());
        assertEquals(0, API_CALLS.get());
    }

    @Test void cannotExecuteToolThatWasNotProvidedToThisAgent() {
        mode = "tool-unavailable";
        Analysis result = agent.analyze("unavailable-tool", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("FAILED", result.status());
        assertEquals(1, CALLS.get());
        assertTrue(result.toolSources().isEmpty());
        assertEquals(0, API_CALLS.get());
    }

    @Test void invalidNewCitationFailsButKeepsPreviouslyExecutedToolEvidence() {
        mode = "tool-bad-citation";
        Analysis result = agent.analyze("bad-tool-citation", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("FAILED", result.status());
        assertEquals(1, result.toolSources().get(0).records().size());
        assertTrue(result.sections().get(1).message().contains("structure-tools:999"));
    }

    private JsonNode lastToolResponse() {
        JsonNode found = null;
        for (JsonNode message : REQUEST.get().path("messages")) if (message.path("role").asText().equals("tool"))
            found = JSON.readTree(message.path("content").asText());
        assertNotNull(found, "后续模型请求应包含工具响应消息");
        return found;
    }

    @Test void analyzesActualStructureServiceOutputUsingOnlyLocalApisAndModel() {
        CollectionProperties properties = new CollectionProperties();
        String base = "http://127.0.0.1:" + SERVER.getAddress().getPort();
        properties.getEndpoints().put("rcsb", base + "/rcsb");
        properties.getEndpoints().put("pdbe", base + "/pdbe");
        ExecutorService source = new CollectionConfiguration().collectionExecutor(2, 4);
        pools.add(source);
        OfficialApiHttpClient http = new OfficialApiHttpClient(properties);
        StructureService service = new StructureService(new RcsbClient(http, properties), new PdbeClient(http, properties), source, properties);
        CollectionResult collected = service.collect(identity, "local-pipeline", () -> false);
        assertEquals("COLLECTED", collected.status());
        assertEquals(9, API_CALLS.get());
        assertEquals(0, CALLS.get(), "采集服务仍保持只采集的职责");
        String snapshot = JSON.writeValueAsString(collected);
        Analysis result = agent.analyze(collected);
        assertEquals("COMPLETED", result.status());
        assertEquals(1, CALLS.get());
        assertEquals(9, API_CALLS.get(), "分析不能重复采集");
        assertEquals(2, source(context(), "pdbe").path("records").size());
        assertTrue(result.sections().get(0).answer().contains("7VV5[rcsb:2][pdbe:2]"));
        assertEquals(snapshot, JSON.writeValueAsString(collected));
    }

    @Test void noHitsRemainsScopedAndPredictionFallbackIsExplicitlyNotCollected() {
        SourceResult search = new SourceResult("rcsb", SourceStatus.NO_HITS, true, 0,
                List.of(), JSON.createObjectNode(), List.of(), List.of());
        Analysis result = agent.analyze("none", identity, List.of(search));
        assertEquals("COMPLETED", result.status());
        assertTrue(result.sections().get(0).answer().contains("本次UniProt交叉引用查询未命中"));
        assertTrue(result.sections().get(1).answer().contains("[rcsb:status]"));
        assertTrue(result.sections().get(2).answer().contains("[推断]"));
        assertTrue(result.sections().get(2).answer().contains("替代分析未完成"));
        assertTrue(context().path("predictionAndHomologyStatus").asText().contains("NOT_COLLECTED"));
        assertEquals(1, context().path("sources").size());
    }

    @Test void failedEmptySearchNeverBecomesNoStructure() {
        SourceResult search = new SourceResult("rcsb", SourceStatus.FAILED, false, -1,
                List.of(), JSON.createObjectNode(), List.of(), List.of("请求失败"));
        Analysis result = agent.analyze("failed-search", identity, List.of(search));
        assertTrue(result.sections().get(0).answer().contains("不能将查询失败或未完成解释为没有结构"));
        assertTrue(result.sections().get(2).answer().contains("尚不能确认"));
        assertFalse(result.sections().get(2).answer().contains("需进入预测模型"));
        assertEquals("FAILED", source(context(), "rcsb").path("status").asText());
        assertTrue(source(context(), "rcsb").path("records").isEmpty());
    }

    @Test void nullResolutionAndMissingDoiRemainMissingRatherThanZeroOrInventedValues() {
        List<SourceResult> sources = sources(true, SourceStatus.SUCCESS, 1, 1);
        ObjectNode raw = (ObjectNode) sources.get(1).records().get(0);
        ((ObjectNode) raw.path("experiment").get(0)).putNull("resolution");
        ((ObjectNode) raw.path("publications").get(0)).remove("doi");
        Analysis result = agent.analyze("missing-fields", identity, sources);
        String table = result.sections().get(0).answer();
        assertTrue(table.contains("未提供/不适用"));
        assertFalse(table.contains(" | 0 | "));
        assertFalse(table.contains("fixture-doi-"));
        JsonNode data = source(context(), "pdbe").path("records").get(0).path("data");
        assertTrue(data.path("experiment").get(0).path("resolution").isNull());
        assertFalse(data.path("publications").get(0).has("doi"));
    }

    @Test void mismatchedEntryMappingCannotIntroduceAnotherStructuresFacts() {
        List<SourceResult> sources = sources(true, SourceStatus.SUCCESS, 1, 1);
        ((ObjectNode) sources.get(1).metadata().path("entries").get(0)).put("rcsbIdentifier", "1UBQ");
        Analysis result = agent.analyze("mismatch", identity, sources);
        assertEquals("COMPLETED", result.status());
        assertTrue(source(context(), "pdbe").path("records").isEmpty());
        assertFalse(result.sections().get(0).answer().contains("6IB"));
        assertFalse(context().path("allowedEvidenceIds").toString().contains("pdbe:1"));
    }

    @Test void excludesOtherChaptersAuditsUnknownFieldsAndSearchScoreFromModelInput() {
        List<SourceResult> sources = new ArrayList<>(sources(true, SourceStatus.SUCCESS, 1, 1));
        sources.add(new SourceResult("clinvar", SourceStatus.SUCCESS, true, 1,
                List.of(JSON.createObjectNode().put("secret", "DO_NOT_SEND")), JSON.createObjectNode(), List.of(), List.of()));
        ((ObjectNode) sources.get(0).records().get(0)).put("score", "DO_NOT_SEND");
        ((ObjectNode) sources.get(1).records().get(0)).put("unknown_field", "DO_NOT_SEND");
        Analysis result = agent.analyze("isolated", identity, sources);
        assertEquals("COMPLETED", result.status());
        String input = context().toString();
        assertFalse(input.contains("DO_NOT_SEND"));
        assertFalse(input.contains("secret-token"));
        assertFalse(input.contains("clinvar"));
        assertEquals(List.of("rcsb", "pdbe"), result.inputCoverage().stream().map(InputCoverage::source).toList());
    }

    @Test void limitsModelRecordsWithoutRenumberingAndKeepsAllEntriesInTable() {
        List<SourceResult> sources = sources(true, SourceStatus.SUCCESS, 35, 35);
        for (JsonNode raw : sources.get(1).records()) {
            ((ObjectNode) raw.path("summary").get(0)).put("title", "A".repeat(590));
            var ligands = ((ObjectNode) raw).putArray("ligandMonomers");
            for (int i = 0; i < 18; i++) ligands.addObject().put("chem_comp_id", "L" + i).put("chem_comp_name", "N".repeat(590));
        }
        String snapshot = JSON.writeValueAsString(sources);
        Analysis result = agent.analyze("budget", identity, sources);
        InputCoverage coverage = result.inputCoverage().stream().filter(c -> c.source().equals("pdbe")).findFirst().orElseThrow();
        assertEquals(35, coverage.collectedRecords());
        assertTrue(coverage.providedRecords() > 0 && coverage.providedRecords() < 35);
        assertTrue(coverage.limited());
        assertTrue(coverage.fieldsReduced());
        assertEquals(35, coverage.summarizedRecords());
        JsonNode inputs = source(context(), "pdbe");
        assertTrue(inputs.path("modelInputLimited").asBoolean());
        assertTrue(inputs.path("records").get(0).path("data").has("projectionLimits"));
        for (int i = 0; i < inputs.path("records").size(); i++) assertEquals("pdbe:" + (i + 1), inputs.path("records").get(i).path("evidenceId").asText());
        assertTrue(result.sections().get(0).answer().contains("[rcsb:35]"));
        assertEquals(snapshot, JSON.writeValueAsString(sources));
    }

    @ParameterizedTest @ValueSource(strings = {"numeric", "mixed-numeric", "unknown", "cross-chapter", "identity-only", "methods-only", "uncited", "empty", "truncated"})
    void rejectsInvalidAnswersAndKeepsTableWithoutRetry(String value) {
        mode = value;
        Analysis result = agent.analyze("invalid", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("FAILED", result.status());
        assertEquals("COMPLETED", result.sections().get(0).status());
        assertTrue(result.sections().get(0).answer().contains("7VV6"));
        assertTrue(result.sections().get(1).answer().isEmpty());
        assertEquals(3, result.sections().size());
        assertTrue(result.answer().contains("3.2 结构缺口与SBDD机会"));
        assertTrue(result.answer().contains("3.3 预测模型与同源结构替代"));
        assertEquals(1, CALLS.get());
    }

    @ParameterizedTest @ValueSource(strings = {"grouped", "fullwidth", "spaced"})
    void normalizesOnlyReferencesThatAreActuallyProvided(String value) {
        mode = value;
        Analysis result = agent.analyze("normalized", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("COMPLETED", result.status(), result.sections().get(1).message());
        assertEquals("依据结构证据分析[pdbe:1][rcsb:1]。", result.sections().get(1).answer());
    }

    @Test void omittedRecordCannotBeCited() {
        mode = "omitted";
        Analysis result = agent.analyze("omitted", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("FAILED", result.status());
        assertTrue(result.sections().get(1).message().contains("pdbe:999"));
        assertEquals(1, CALLS.get());
    }

    @Test void modelErrorIsSanitizedAndTableSurvives() {
        mode = "error";
        Analysis result = agent.analyze("error", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("FAILED", result.status());
        assertFalse(JSON.writeValueAsString(result).contains("private-server-error"));
        assertFalse(result.answer().isBlank());
        assertEquals(1, CALLS.get());
    }

    @Test void modelTimeoutIsDistinctAndNotRetried() {
        mode = "timeout";
        Analysis result = agent.analyze("timeout", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
        assertEquals("TIMED_OUT", result.status(), result.sections().get(1).message());
        assertEquals(1, CALLS.get());
        assertTrue(result.answer().contains("7VV6"));
    }

    @Test void missingSourcesSkipModelAndIdentityGateRejectsBeforeModel() {
        Analysis result = agent.analyze("missing-sources", identity, List.of());
        assertEquals("FAILED", result.status());
        assertThrows(NullPointerException.class, () -> agent.analyze("missing-id", null, List.of()));
        assertEquals(0, CALLS.get());
    }

    @Test void duplicateStructureSourcesAreRejectedBeforeModel() {
        List<SourceResult> sources = new ArrayList<>(sources(true, SourceStatus.SUCCESS, 1, 1));
        sources.add(sources.get(0));
        assertThrows(IllegalArgumentException.class, () -> agent.analyze("duplicate", identity, sources));
        assertEquals(0, CALLS.get());
    }

    @Test void cancellationBeforeStartDoesNotCallModel() {
        assertThrows(CancellationException.class, () -> agent.analyze("cancelled", identity,
                sources(true, SourceStatus.SUCCESS, 1, 1), () -> true));
        assertEquals(0, CALLS.get());
    }

    @Test void cancellationDuringModelCallDiscardsLateAnswer() throws Exception {
        mode = "held";
        ExecutorService workflow = Executors.newSingleThreadExecutor();
        pools.add(workflow);
        AtomicBoolean cancelled = new AtomicBoolean();
        List<SourceResult> sources = sources(true, SourceStatus.SUCCESS, 1, 1);
        Future<Analysis> pending = workflow.submit(() -> agent.analyze("inflight-cancel", identity, sources, cancelled::get));
        try {
            assertTrue(modelEntered.await(2, TimeUnit.SECONDS));
            cancelled.set(true);
            ExecutionException error = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, error.getCause());
            assertEquals(1, CALLS.get());
        } finally { modelRelease.countDown(); }
    }

    @Test void fullLlmPoolDoesNotRunModelOnCallerAndKeepsInventory() throws Exception {
        ExecutorService pool = pool();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        pool.submit(() -> { started.countDown(); release.await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        pool.submit(() -> null);
        try {
            Analysis result = localAgent(pool).analyze("rejected", identity, sources(true, SourceStatus.SUCCESS, 1, 1));
            assertEquals("FAILED", result.status());
            assertTrue(result.sections().get(1).message().contains("线程池"));
            assertTrue(result.answer().contains("7VV6"));
            assertEquals(0, CALLS.get());
        } finally { release.countDown(); }
    }

    @Test void queuedAnalysisRespondsToCancellationAndDoesNotStartLater() throws Exception {
        ExecutorService pool = pool();
        ExecutorService workflow = Executors.newSingleThreadExecutor();
        pools.add(workflow);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        pool.submit(() -> { started.countDown(); release.await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        StructureAgent local = localAgent(pool);
        AtomicBoolean cancelled = new AtomicBoolean();
        Future<Analysis> pending = workflow.submit(() -> local.analyze("queued-cancel", identity,
                sources(true, SourceStatus.SUCCESS, 1, 1), cancelled::get));
        waitForQueue(pool);
        cancelled.set(true);
        ExecutionException error = assertThrows(ExecutionException.class, () -> pending.get(3, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause());
        release.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS));
        assertEquals(0, CALLS.get());
    }

    @Test void shutdownNowDoesNotLeaveRemovedQueuedAnalysisWaitingForever() throws Exception {
        ExecutorService pool = pool(), workflow = Executors.newSingleThreadExecutor();
        pools.add(workflow);
        CountDownLatch started = new CountDownLatch(1);
        pool.submit(() -> { started.countDown(); new CountDownLatch(1).await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        StructureAgent local = localAgent(pool);
        Future<Analysis> pending = workflow.submit(() -> local.analyze("shutdown", identity, sources(true, SourceStatus.SUCCESS, 1, 1)));
        waitForQueue(pool);
        pool.shutdownNow();
        Analysis result = pending.get(3, TimeUnit.SECONDS);
        assertEquals("FAILED", result.status());
        assertTrue(result.sections().get(1).message().contains("关闭"));
        assertTrue(result.answer().contains("7VV6"));
        assertEquals(0, CALLS.get());
    }

    private ExecutorService pool() {
        ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1);
        pools.add(pool);
        return pool;
    }

    private StructureAgent localAgent(ExecutorService pool) throws IOException {
        String base = "prompts/third_structure/";
        return new StructureAgent(pool, builder, new ClassPathResource(base + "analysis-system.txt"),
                new ClassPathResource(base + "analysis-user.txt"), new ClassPathResource(base + "chapter-framework.txt"),
                new ClassPathResource(base + "evidence-methods.json"), "structure-test-model", structureTools, java.time.Duration.ofSeconds(120));
    }

    private void waitForQueue(ExecutorService pool) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (((ThreadPoolExecutor) pool).getQueue().isEmpty() && System.nanoTime() < deadline) Thread.onSpinWait();
        assertFalse(((ThreadPoolExecutor) pool).getQueue().isEmpty());
    }

    private JsonNode context() {
        String user = REQUEST.get().path("messages").get(1).path("content").asText();
        String start = "<collection_evidence>";
        return JSON.readTree(user.substring(user.indexOf(start) + start.length(), user.indexOf("</collection_evidence>")).strip());
    }

    private JsonNode source(JsonNode context, String name) {
        for (JsonNode input : context.path("sources")) if (input.path("source").asText().equals(name)) return input;
        throw new AssertionError("Missing source: " + name);
    }

    private List<SourceResult> sources(boolean complete, SourceStatus status, int total, int count) {
        List<JsonNode> hits = new ArrayList<>(), records = new ArrayList<>();
        ObjectNode metadata = JSON.createObjectNode();
        var entries = metadata.putArray("entries");
        for (int i = 0; i < count; i++) {
            String id = i == 0 ? "7VV6" : i == 1 ? "7VV5" : String.format("1%03d", i);
            hits.add(JSON.createObjectNode().put("identifier", id).put("score", 1));
            ObjectNode record = JSON.createObjectNode().put("pdbId", id.toLowerCase(Locale.ROOT));
            record.putArray("summary").addObject().put("title", "Original title").putArray("experimental_method").add("Electron Microscopy");
            record.putArray("experiment").addObject().put("resolution", 3.3);
            record.putArray("ligandMonomers").addObject().put("chem_comp_id", "6IB");
            record.putArray("publications").addObject().put("doi", "fixture-doi-" + id.toLowerCase(Locale.ROOT));
            records.add(record);
            ObjectNode entry = entries.addObject().put("rcsbIdentifier", id).put("recordStartIndex", i + 1)
                    .put("recordCount", 1).put("status", "SUCCESS").put("complete", true);
            ObjectNode datasets = entry.putObject("metadata").putObject("datasets");
            for (String part : List.of("summary", "experiment", "ligand_monomers", "publications"))
                datasets.putObject(part).put("status", "SUCCESS").put("complete", true).put("recordCount", 1);
        }
        RequestAudit audit = new RequestAudit("GET", "http://fixture/?api_key=secret-token", null, null, null, 200, "");
        return List.of(new SourceResult("rcsb", status, complete, total, List.copyOf(hits), JSON.createObjectNode(), List.of(), List.of()),
                new SourceResult("pdbe", status, complete, total, List.copyOf(records), metadata, List.of(audit), List.of()));
    }

    private static HttpServer server() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(HTTP_THREADS);
            server.createContext("/chat/completions", StructureAgentTest::respond);
            server.createContext("/rcsb", StructureAgentTest::respondStructure);
            server.createContext("/pdbe", StructureAgentTest::respondStructure);
            server.start();
            return server;
        } catch (IOException error) { throw new ExceptionInInitializerError(error); }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        CALLS.incrementAndGet();
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        REQUEST.set(request);
        String activeMode = mode;
        if (activeMode.equals("held")) {
            CountDownLatch release = modelRelease;
            modelEntered.countDown();
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
        if (activeMode.equals("timeout")) {
            try { Thread.sleep(1500); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
        String user = request.path("messages").get(1).path("content").asText();
        String normal = user.contains("\"evidenceId\":\"pdbe:1\"") ? "结构线索需结合条目证据核验[pdbe:1]。" : "本次结构查询范围及缺口需保留[rcsb:status]。";
        String answer = switch (activeMode) {
            case "numeric" -> "数字引用[1]。";
            case "mixed-numeric" -> "混合引用[1][pdbe:1]。";
            case "unknown" -> "无效引用[unknown:1]。";
            case "cross-chapter" -> "跨章引用[clinvar:1]。";
            case "identity-only" -> "只有身份[identity:verified]。";
            case "methods-only" -> "只有方法[methods:interpretation]。";
            case "uncited" -> "没有证据引用。";
            case "empty" -> "";
            case "omitted" -> "未提供的原始记录[pdbe:999]。";
            case "grouped" -> "依据结构证据分析[pdbe:1, rcsb:1]。";
            case "fullwidth" -> "依据结构证据分析【pdbe：1、rcsb：1】。";
            case "spaced" -> "依据结构证据分析[ pdbe : 1 ][ rcsb : 1 ]。";
            default -> normal;
        };
        boolean failed = activeMode.equals("error");
        byte[] body = (activeMode.startsWith("tool-") ? toolReply(request, activeMode) : failed ? "private-server-error" : JSON.writeValueAsString(Map.of("id", "fixture", "object", "chat.completion",
                "model", "structure-test-model", "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", answer),
                        "finish_reason", activeMode.equals("truncated") ? "length" : "stop"))))).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        try {
            exchange.sendResponseHeaders(failed ? 503 : 200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        } catch (IOException ignored) { /* 超时或取消后客户端可能已断开。 */ }
        finally { exchange.close(); }
    }

    private static String toolReply(JsonNode request, String mode) {
        long previous = request.path("messages").valueStream().filter(message -> message.path("role").asText().equals("tool")).count();
        ObjectNode response = JSON.createObjectNode().put("id", "tool-fixture").put("object", "chat.completion").put("model", "structure-test-model");
        ObjectNode choice = response.putArray("choices").addObject().put("index", 0);
        ObjectNode message = choice.putObject("message").put("role", "assistant");
        if (previous == 0 || mode.equals("tool-limit") || mode.equals("tool-two") && previous == 1) {
            String name = "get_pdb_details", arguments = "{\"pdbId\":\"7VV6\"}";
            if (mode.equals("tool-limit") || mode.equals("tool-two") && previous == 1) {
                name = "search_experimental_structures"; arguments = "{\"uniprotAccession\":\"Q96LB1\"}";
            }
            if (mode.equals("tool-invalid")) arguments = "{\"pdbId\":\"1UBQ\"}";
            if (mode.equals("tool-malformed")) arguments = "{\"pdbId\":";
            if (mode.equals("tool-wrong-identity")) { name = "search_experimental_structures"; arguments = "{\"uniprotAccession\":\"P69905\"}"; }
            if (mode.equals("tool-unavailable")) { name = "find_predicted_models"; arguments = "{\"uniprotAccession\":\"Q96LB1\",\"provider\":\"alphafold\"}"; }
            message.put("content", "");
            message.putArray("tool_calls").addObject().put("id", "call_" + previous).put("type", "function")
                    .putObject("function").put("name", name).put("arguments", arguments);
            choice.put("finish_reason", "tool_calls");
        } else {
            String text = mode.equals("tool-bad-citation") ? "错误新引用[structure-tools:999]。"
                    : "本次工具返回了核验结果[structure-tools:1]。" + (mode.equals("tool-two") ? "补查清单[structure-tools:2]。" : "");
            message.put("content", text); choice.put("finish_reason", "stop");
        }
        return response.toString();
    }

    private static void respondStructure(HttpExchange exchange) throws IOException {
        API_CALLS.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        ObjectNode root = JSON.createObjectNode();
        if (path.equals("/rcsb")) {
            exchange.getRequestBody().readAllBytes();
            root.put("result_type", "entry").put("total_count", 2);
            var rows = root.putArray("result_set");
            rows.addObject().put("identifier", "7VV6");
            rows.addObject().put("identifier", "7VV5");
        } else {
            String[] parts = path.split("/");
            var rows = root.putArray(parts[3]);
            switch (parts[2]) {
                case "summary" -> rows.addObject().put("title", "Local fixture").putArray("experimental_method").add("Electron Microscopy");
                case "experiment" -> rows.addObject().put("resolution", 3.3);
                case "ligand_monomers" -> rows.addObject().put("chem_comp_id", "6IB");
                case "publications" -> rows.addObject().put("doi", "fixture-doi-" + parts[3]);
                default -> throw new IOException("Unexpected local fixture path");
            }
        }
        byte[] body = JSON.writeValueAsString(root).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (var stream = exchange.getResponseBody()) { stream.write(body); }
        finally { exchange.close(); }
    }
}
