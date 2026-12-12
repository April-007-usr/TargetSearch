package com.targetsearch.agents;

import com.sun.net.httpserver.*;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.tools.BiologyToolExecutor;
import com.targetsearch.tools.BiologyToolCatalog;
import com.targetsearch.client.PubMedClient;
import com.targetsearch.client.StepSearchClient;
import com.targetsearch.client.WebSearchClient;
import com.targetsearch.client.WebFetchClient;
import com.targetsearch.service.ResearchTrendService;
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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class BiologyAgentTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ExecutorService HTTP = Executors.newFixedThreadPool(3);
    private static final AtomicInteger CALLS = new AtomicInteger(), WEB = new AtomicInteger();
    private static final AtomicReference<JsonNode> REQUEST = new AtomicReference<>();
    private static final HttpServer SERVER = server();
    private static volatile String mode = "success";
    private static volatile CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    private static volatile CountDownLatch recoveryEntered = new CountDownLatch(1);
    @Autowired BiologyAgent agent;
    @Autowired BiologyToolExecutor tools;
    @Autowired ChatClient.Builder builder;
    private final List<ExecutorService> pools = new ArrayList<>();
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17949", "ENSG00000183695", "Q96LB1", 9606, "Homo sapiens", true, List.of("MRGX2"));

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.deepseek.api-key", () -> "local-key");
        registry.add("spring.ai.deepseek.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
        registry.add("spring.ai.deepseek.chat.model", () -> "biology-test-model");
        registry.add("spring.ai.retry.max-attempts", () -> 0);
        registry.add("spring.http.clients.read-timeout", () -> "1s");
        registry.add("research.step-search.endpoint", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/mcp");
        registry.add("research.step-search.api-key", () -> "step-local-key"); registry.add("research.step-search.enabled", () -> true);
        registry.add("research.web-fetch.provider", () -> "step-search");
        registry.add("research.web-search.provider", () -> "step-search");
        registry.add("research.biology-agent.max-format-retries", () -> 0);
    }
    @BeforeEach void reset() { mode = "success"; CALLS.set(0); WEB.set(0); REQUEST.set(null); entered = new CountDownLatch(1); release = new CountDownLatch(1); recoveryEntered = new CountDownLatch(1); }
    @AfterEach void stopPools() throws Exception { release.countDown(); pools.forEach(ExecutorService::shutdownNow); for (var pool : pools) assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS)); }
    @AfterAll static void stop() throws Exception { SERVER.stop(0); HTTP.shutdownNow(); assertTrue(HTTP.awaitTermination(3, TimeUnit.SECONDS)); }

    @Test void sendsFourRealToolDefinitionsAndGeneratesThreeSectionsWithDeterministicTableAndZeroToolCalls() {
        var sources = sources(); String before = JSON.writeValueAsString(sources);
        Analysis result = agent.analyze("biology-zero", identity, sources);
        assertEquals("COMPLETED", result.status(), result.message()); assertEquals(1, CALLS.get()); assertEquals(0, WEB.get());
        assertEquals(List.of("2.1", "2.2", "2.3"), result.sections().stream().map(SectionAnalysis::id).toList());
        assertTrue(result.answer().startsWith("第二章 生物学与通路"));
        assertTrue(result.sections().get(2).answer().contains("2023～2025 | 3（已取得完整年度小计） | 2/3年"));
        assertTrue(result.sections().get(2).answer().contains("缺失或未完整：2025"));
        assertTrue(result.sections().get(2).answer().contains("窗口末3年年均（2023—2025）"));
        assertEquals("MISSING_COMPLETE_YEARS", context().at("/researchTrend/comparison/reason").asText());
        assertEquals("[2025]", context().at("/researchTrend/coverage/missingYears").toString());
        assertTrue(result.inputCoverage().stream().filter(item -> item.source().equals("pubmed-annual"))
                .findFirst().orElseThrow().statistics().has("comparison"));
        assertEquals(List.of("search_pubmed", "get_pubmed_details", "search_biology_sources", "read_biology_source"), REQUEST.get().path("tools").valueStream().map(row -> row.path("function").path("name").asText()).toList());
        assertTrue(REQUEST.get().path("tools").get(0).path("function").path("parameters").isObject());
        assertEquals("json_object", REQUEST.get().path("response_format").path("type").asText());
        assertFalse(REQUEST.get().toString().contains("{responseExample}"));
        assertTrue(REQUEST.get().toString().contains("JSON格式示例"));
        assertTrue(result.toolSources().isEmpty()); assertEquals(before, JSON.writeValueAsString(sources));
        assertFalse(context().toString().contains("private-audit-key")); assertFalse(context().toString().contains("original XML"));
    }

    @Test void executesCachedPubmedToolAndContinuesModelWithDynamicEvidenceCitation() {
        mode = "tool-pubmed";
        Analysis result = agent.analyze("biology-pubmed", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(2, CALLS.get()); assertEquals(0, WEB.get());
        assertTrue(result.sections().get(1).answer().contains("[biology-tools:1]"));
        assertTrue(result.toolSources().get(0).records().get(0).path("cached").asBoolean());
        assertTrue(result.inputCoverage().stream().anyMatch(value -> value.source().equals("biology-tools")));
        JsonNode returned = lastToolResponse(); assertFalse(returned.path("result").path("records").get(0).has("rawXml"));
    }

    @Test void displaysTwentyFiveAnnualMeasurementsAsFiveSummedPeriodsWhileRetainingAnnualModelData() {
        List<JsonNode> rows = new ArrayList<>();
        for (int year = 2001; year <= 2025; year++) rows.add(JSON.createObjectNode().put("year", year).put("count", year - 2000).put("periodComplete", true));
        var metadata = JSON.createObjectNode().put("firstYear", 2001).put("lastYear", 2025);
        List<SourceResult> input = new ArrayList<>(sources()); input.removeIf(source -> source.source().equals("pubmed-annual"));
        input.add(source("pubmed-annual", rows, metadata));
        String before = JSON.writeValueAsString(input);
        Analysis result = agent.analyze("five-year-periods", identity, input);
        String text = result.sections().get(2).answer();
        assertEquals("COMPLETED", result.status(), result.sections().toString());
        assertTrue(text.contains("2001～2005 | 15 | 5/5年；完整统计 | [pubmed-annual:1]"));
        assertTrue(text.contains("2006～2010 | 40 | 5/5年；完整统计 | [pubmed-annual:6]"));
        assertTrue(text.contains("2011～2015 | 65 |")); assertTrue(text.contains("2016～2020 | 90 |"));
        assertTrue(text.contains("2021～2025 | 115 |"));
        assertEquals(5, text.lines().filter(line -> line.matches("20\\d{2}～20\\d{2} \\|.*")).count());
        assertFalse(text.contains("2001 | 1 |"));
        assertTrue(text.contains("[pubmed-annual:25]"));
        JsonNode provided = context().path("sources").valueStream().filter(row -> row.path("source").asText().equals("pubmed-annual")).findFirst().orElseThrow();
        assertEquals(25, provided.path("records").size());
        assertEquals(24, context().at("/researchTrend/comparison/recentWindow/annualMean").asDouble());
        assertEquals(before, JSON.writeValueAsString(input));
    }

    @Test void partialFiveYearPeriodsDiscloseMissingAndDuplicateYearsWithoutReplacingThemByZero() {
        List<SourceResult> input = new ArrayList<>(sources()); input.removeIf(source -> source.source().equals("pubmed-annual"));
        var partialYear = JSON.createObjectNode().put("year", 2006).put("count", 99).put("periodComplete", false);
        input.add(source("pubmed-annual", List.of(
                JSON.createObjectNode().put("year",2001).put("count",3).put("periodComplete",true),
                JSON.createObjectNode().put("year",2001).put("count",30).put("periodComplete",true),
                JSON.createObjectNode().put("year",2005).put("count",0).put("periodComplete",true), partialYear,
                JSON.createObjectNode().put("year",2007).put("count",7).put("periodComplete",true)),
                JSON.createObjectNode().put("firstYear",2001).put("lastYear",2007)));
        String text = agent.analyze("partial-periods", identity, input).sections().get(2).answer();
        assertTrue(text.contains("2001～2005 | 0（已取得完整年度小计） | 1/5年"));
        assertTrue(text.contains("2001（重复）")); assertTrue(text.contains("2002"));
        assertTrue(text.contains("2006～2007 | 7（已取得完整年度小计） | 1/2年；不足5年"));
        assertTrue(text.contains("2006（年度未完整）"));
        assertTrue(text.contains("[pubmed-annual:3]")); assertTrue(text.contains("[pubmed-annual:5]"));
        assertFalse(text.contains(" | 99 |")); assertFalse(text.contains("2006～2010"));
    }

    @Test void executesStepSearchDiscoveryThenReadsTheActualReturnedUrlAndPersistsBothCalls() {
        mode = "tool-web";
        Analysis result = agent.analyze("biology-web", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(3, CALLS.get()); assertEquals(2, WEB.get());
        assertEquals(2, result.toolSources().get(0).records().size());
        assertEquals("json_object", REQUEST.get().path("response_format").path("type").asText());
        assertEquals("search_biology_sources", result.toolSources().get(0).records().get(0).path("toolName").asText());
        assertEquals("read_biology_source", result.toolSources().get(0).records().get(1).path("toolName").asText());
        assertTrue(result.sections().get(0).answer().contains("[biology-tools:2]"));
        assertTrue(result.toolSources().get(0).records().get(1).path("result").path("records").get(0).path("mcpResult").toString().contains("actual-page-content"));
    }

    @Test void modelSelectsSelfHostedSearchThenLocalFetchAndReceivesAuditableEvidenceWithoutAnyStepSearchCall() throws Exception {
        mode = "tool-web";
        ExecutorService modelPool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(modelPool);
        ExecutorService sourcePool = new CollectionConfiguration().collectionExecutor(1, 1); pools.add(sourcePool);
        WebSearchClient searcher = new WebSearchClient(true, "http://127.0.0.1:" + SERVER.getAddress().getPort(), Duration.ofSeconds(1));
        WebFetchClient fetcher = mock(WebFetchClient.class); when(fetcher.configured()).thenReturn(true);
        when(fetcher.fetch(eq("https://example.org/biology"), eq(8000), any())).thenReturn(source("web-fetch",
                List.of(JSON.createObjectNode().put("text", "Actual fetched page").put("fullText", "Full retained text")), JSON.createObjectNode()));
        StepSearchClient step = mock(StepSearchClient.class);
        var callbacks = new BiologyToolExecutor(mock(PubMedClient.class), new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")),
                sourcePool, 6, Duration.ofSeconds(2), step, fetcher, "local", searcher, "searxng");
        var local = new BiologyAgent(modelPool, builder, new ClassPathResource("prompts/second_biology/analysis-system.txt"),
                new ClassPathResource("prompts/second_biology/analysis-user.txt"), new ClassPathResource("prompts/second_biology/chapter-framework.txt"),
                new ClassPathResource("prompts/second_biology/evidence-methods.json"), "biology-test-model", callbacks, Duration.ofSeconds(5), new ResearchTrendService(), 0, 3,
                new ClassPathResource("prompts/second_biology/section-recovery.txt"));
        Analysis result = local.analyze("biology-searxng", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(3, CALLS.get()); assertEquals(1, WEB.get());
        var rows = result.toolSources().get(0).records(); assertEquals(2, rows.size());
        assertEquals("web-search", rows.get(0).path("result").path("source").asText());
        assertEquals(200, rows.get(0).path("result").path("requests").get(0).path("httpStatus").asInt());
        assertTrue(rows.get(0).path("result").path("metadata").has("rawResponse"));
        assertTrue(result.sections().get(0).answer().contains("[biology-tools:2]"));
        assertFalse(lastToolResponse().path("result").path("records").get(0).has("fullText"));
        verify(step, never()).search(anyString(), anyInt(), any()); verify(step, never()).fetch(anyString(), anyInt(), any());
    }

    @Test void failedWebToolStillAllowsHonestGapStatementAndPreservesSuccessfulInitialEvidence() {
        mode = "tool-web-failed";
        Analysis result = agent.analyze("biology-web-gap", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString());
        assertFalse(result.toolSources().get(0).complete()); assertEquals("FAILED", result.toolSources().get(0).records().get(0).path("status").asText());
        assertTrue(result.answer().contains("2023～2025 | 3")); assertFalse(result.toString().contains("private-provider-error"));
    }

    @ParameterizedTest @ValueSource(strings = {"numeric", "unknown", "identity-only", "omitted"})
    void invalidCitationFailsOnlyTheAffectedSectionAndPreservesOtherSectionsAndAnnualTable(String value) {
        mode = value; Analysis result = agent.analyze("bad-citation", identity, sources());
        assertEquals("FAILED", result.status()); assertEquals("FAILED", result.sections().get(0).status());
        assertEquals("COMPLETED", result.sections().get(1).status()); assertEquals("COMPLETED", result.sections().get(2).status());
        assertTrue(result.answer().contains("2023～2025 | 3"));
        assertEquals(1, CALLS.get());
    }

    @ParameterizedTest @ValueSource(strings = {"invalid-json", "empty", "truncated", "error"})
    void failedModelOutputKeepsProgramGeneratedTableAndDoesNotRetry(String value) {
        mode = value; Analysis result = agent.analyze("model-failure", identity, sources());
        assertEquals("FAILED", result.status()); assertTrue(result.answer().contains("2023～2025 | 3")); assertEquals(1, CALLS.get());
    }

    @Test void normalizesGroupedAndFullwidthReferencesButDoesNotRenumberSourceArrays() {
        mode = "grouped"; Analysis result = agent.analyze("grouped", identity, sources());
        assertEquals("COMPLETED", result.status()); assertTrue(result.sections().get(0).answer().contains("[pubmed:1][uniprot:1]"));
    }

    @ParameterizedTest @ValueSource(strings = {"fenced", "bom"})
    void harmlessJsonPackagingIsRemovedLocallyWithoutAnotherModelRequest(String value) {
        mode = value; Analysis result = agent.analyze("packaging", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(1, CALLS.get());
        assertEquals(value.equals("fenced") ? "JSON_CODE_FENCE" : "BOM", result.interpretationGuide().at("/modelOutputDiagnostics/normalization").asText());
    }

    @Test void formatRepairRunsWithoutToolsAndPreservesTheOriginalScientificTextAndReferences() throws Exception {
        mode = "format-recover"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofSeconds(5), 3).analyze("recover", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(2, CALLS.get()); assertEquals(0, WEB.get());
        assertTrue(!REQUEST.get().has("tools") || REQUEST.get().path("tools").isEmpty());
        assertEquals("json_object", REQUEST.get().at("/response_format/type").asText());
        assertEquals(1, result.interpretationGuide().at("/modelOutputDiagnostics/formatRepairAttempts").asInt());
        assertEquals("REPAIRED", result.interpretationGuide().at("/modelOutputDiagnostics/formatStatus").asText());
        assertTrue(result.sections().get(0).answer().contains("功能与通路线索[uniprot:1]"));
        assertTrue(result.toolSources().isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"format-exhaust", "format-changed"})
    void formatRepairStopsAfterThreeAttemptsAndCannotIntroduceNewScientificContent(String value) throws Exception {
        mode = value; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofSeconds(5), 3).analyze("exhaust", identity, sources());
        assertEquals("FAILED", result.status()); assertEquals(4, CALLS.get()); assertEquals(0, WEB.get());
        assertEquals(3, result.interpretationGuide().at("/modelOutputDiagnostics/formatRepairAttempts").asInt());
        assertTrue(result.sections().get(0).message().contains("格式修复已尝试3次"));
        assertFalse(result.answer().contains("虚构新内容")); assertTrue(result.answer().contains("2023～2025 | 3"));
        assertEquals(value.equals("format-changed") ? "REPAIR_CHANGED_CONTENT" : "INVALID_JSON",
                result.interpretationGuide().at("/modelOutputDiagnostics/lastFormatFailure/reason").asText());
    }

    @Test void repairedJsonStillCannotUseUnknownEvidenceIds() throws Exception {
        mode = "format-bad-reference"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofSeconds(5), 3).analyze("repair-citation", identity, sources());
        assertEquals(2, CALLS.get()); assertEquals("FAILED", result.sections().get(0).status());
        assertEquals("COMPLETED", result.sections().get(1).status()); assertEquals("COMPLETED", result.sections().get(2).status());
    }

    @ParameterizedTest @ValueSource(strings = {"trailing", "duplicate-json"})
    void ambiguousJsonIsNotSilentlyAccepted(String value) {
        mode = value; Analysis result = agent.analyze("ambiguous", identity, sources());
        assertEquals("FAILED", result.status()); assertEquals(1, CALLS.get());
    }

    @Test void totalDeadlineIncludesFormatRepairAndPreventsFurtherAttempts() throws Exception {
        mode = "format-slow"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofMillis(250), 3).analyze("repair-deadline", identity, sources());
        assertEquals("TIMED_OUT", result.status()); assertTrue(CALLS.get() <= 2);
        assertTrue(result.answer().contains("2023～2025 | 3"));
    }

    @ParameterizedTest @ValueSource(strings = {"missing-recover", "blank-recover", "null-recover", "object-recover"})
    void regeneratesOnlyMissingTrendBodyAndKeepsSuccessfulSectionsWithoutTools(String value) {
        mode = value;
        Analysis result = agent.analyze("recover-trend", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(2, CALLS.get()); assertEquals(0, WEB.get());
        assertEquals("功能与通路线索[uniprot:1]。", result.sections().get(0).answer());
        assertEquals("表型仍需核验[pubmed:1]。", result.sections().get(1).answer());
        assertTrue(result.sections().get(2).answer().contains("补生成的趋势解读[pubmed-annual:summary]"));
        assertTrue(result.sections().get(2).answer().contains("2023～2025 | 3"));
        assertTrue(!REQUEST.get().has("tools") || REQUEST.get().path("tools").isEmpty());
        assertEquals("json_object", REQUEST.get().at("/response_format/type").asText());
        assertEquals(1, result.interpretationGuide().at("/modelOutputDiagnostics/sectionRecovery:2.3/attempts").asInt());
        assertNotEquals("VALID_BODY", result.interpretationGuide().at("/modelOutputDiagnostics/initialSections/2.3/reason").asText());
        assertFalse(REQUEST.get().toString().contains("private-audit-key"));
    }

    @Test void missingBodyRetriesStopAfterThreeAndKeepOtherSectionsAndTable() {
        mode = "recovery-exhaust";
        Analysis result = agent.analyze("exhaust-trend", identity, sources());
        assertEquals(4, CALLS.get()); assertEquals("FAILED", result.sections().get(2).status());
        assertEquals("COMPLETED", result.sections().get(0).status()); assertEquals("COMPLETED", result.sections().get(1).status());
        assertTrue(result.sections().get(2).message().contains("补生成已尝试3次"));
        assertTrue(result.sections().get(2).answer().contains("2023～2025 | 3"));
    }

    @Test void sectionRecoveryCanBeDisabled() throws Exception {
        mode = "missing-recover"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofSeconds(5), 0, 0).analyze("disabled", identity, sources());
        assertEquals(1, CALLS.get()); assertEquals("FAILED", result.sections().get(2).status());
    }

    @Test void recoveryStillRejectsUnknownCitationsBeforeAcceptingANextAttempt() {
        mode = "recovery-reference";
        Analysis result = agent.analyze("recover-reference", identity, sources());
        assertEquals(3, CALLS.get()); assertEquals("COMPLETED", result.status());
        assertFalse(result.answer().contains("unknown:999"));
    }

    @Test void recoveryServiceErrorsDoNotRetryOrDiscardSuccessfulSections() {
        mode = "recovery-error";
        Analysis result = agent.analyze("recover-error", identity, sources());
        assertEquals(2, CALLS.get()); assertEquals("FAILED", result.status());
        assertEquals("COMPLETED", result.sections().get(0).status()); assertEquals("COMPLETED", result.sections().get(1).status());
        assertFalse(result.toString().contains("private-provider-error"));
    }

    @Test void recoveryTimeoutPreservesAlreadyCompletedSections() throws Exception {
        mode = "recovery-slow"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofMillis(350)).analyze("recover-timeout", identity, sources());
        assertEquals(0, recoveryEntered.getCount()); assertEquals(2, CALLS.get());
        assertEquals("TIMED_OUT", result.status()); assertEquals("TIMED_OUT", result.sections().get(2).status());
        assertEquals("COMPLETED", result.sections().get(0).status()); assertEquals("COMPLETED", result.sections().get(1).status());
        assertTrue(result.sections().get(2).answer().contains("2023～2025 | 3"));
    }

    @Test void cancellationDuringRecoveryStopsFurtherRequests() throws Exception {
        mode = "recovery-slow"; AtomicBoolean cancelled = new AtomicBoolean();
        ExecutorService caller = Executors.newSingleThreadExecutor(); pools.add(caller);
        Future<Analysis> result = caller.submit(() -> agent.analyze("cancel-recover", identity, sources(), cancelled::get));
        assertTrue(recoveryEntered.await(3, TimeUnit.SECONDS)); cancelled.set(true);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, failure.getCause()); assertEquals(2, CALLS.get());
    }

    @Test void syntaxRepairCanLeaveMissingContentForSeparateSectionGeneration() throws Exception {
        mode = "format-missing"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofSeconds(5), 3).analyze("format-then-section", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(3, CALLS.get());
        assertEquals(1, result.interpretationGuide().at("/modelOutputDiagnostics/formatRepairAttempts").asInt());
        assertEquals(1, result.interpretationGuide().at("/modelOutputDiagnostics/sectionRecovery:2.3/attempts").asInt());
    }

    @Test void recoveryReusesActualToolEvidenceWithoutExecutingToolsAgainOrSendingRawAudits() {
        mode = "tool-pubmed-missing";
        Analysis result = agent.analyze("recover-tool", identity, sources());
        assertEquals("COMPLETED", result.status(), result.sections().toString()); assertEquals(3, CALLS.get()); assertEquals(0, WEB.get());
        assertEquals(1, result.toolSources().get(0).records().size());
        assertTrue(result.sections().get(2).answer().contains("[biology-tools:1]"));
        JsonNode evidence = context().path("toolEvidence").get(0);
        assertEquals("biology-tools:1", evidence.path("evidenceId").asText());
        assertFalse(evidence.path("result").has("requests"));
        assertFalse(evidence.toString().contains("private-audit-key"));
        for (JsonNode row : evidence.path("result").path("records")) assertFalse(row.has("rawXml"));
    }

    @Test void projectionsDiscloseLongTextLimitsWithoutModifyingOriginalEvidence() {
        List<SourceResult> sources = sources();
        ((tools.jackson.databind.node.ObjectNode) sources.get(1).records().get(0).path("abstract").get(0)).put("text", "X".repeat(6000));
        Analysis result = agent.analyze("projection", identity, sources);
        assertEquals("COMPLETED", result.status());
        assertTrue(result.inputCoverage().stream().filter(value -> value.source().equals("pubmed")).findFirst().orElseThrow().limited());
        assertEquals(6000, sources.get(1).records().get(0).path("abstract").get(0).path("text").asText().length());
    }

    @Test void rejectsUnreviewedIdentityAndCancellationBeforeStartingTheModel() {
        Identity invalid = new Identity(identity.symbol(), "", "", identity.uniprotAccession(), 9606, "Homo sapiens", false, List.of());
        assertThrows(IllegalArgumentException.class, () -> agent.analyze("invalid", invalid, sources()));
        assertThrows(CancellationException.class, () -> agent.analyze("cancel", identity, sources(), () -> true)); assertEquals(0, CALLS.get());
    }

    @Test void queueRejectionAndQueueTimeoutDoNotCallTheModelAndKeepTheTable() throws Exception {
        ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        CountDownLatch occupied = new CountDownLatch(1);
        pool.submit(() -> { occupied.countDown(); release.await(); return null; }); assertTrue(occupied.await(2, TimeUnit.SECONDS));
        BiologyAgent local = local(pool, Duration.ofMillis(150));
        assertEquals("TIMED_OUT", local.analyze("queue-timeout", identity, sources()).status());
        ((ThreadPoolExecutor) pool).purge();
        pool.submit(() -> null);
        Analysis rejected = local.analyze("queue-full", identity, sources());
        assertEquals("FAILED", rejected.status()); assertTrue(rejected.answer().contains("2023～2025 | 3")); assertEquals(0, CALLS.get());
    }

    @Test void totalDeadlineStopsSlowModelWithoutLosingTheAnnualTable() throws Exception {
        mode = "slow"; ExecutorService pool = new CollectionConfiguration().llmExecutor(1, 1); pools.add(pool);
        Analysis result = local(pool, Duration.ofMillis(150)).analyze("deadline", identity, sources());
        assertEquals("TIMED_OUT", result.status()); assertTrue(result.answer().contains("2023～2025 | 3"));
    }

    private BiologyAgent local(ExecutorService pool, Duration budget) throws Exception {
        return local(pool, budget, 0);
    }
    private BiologyAgent local(ExecutorService pool, Duration budget, int maxFormatRetries) throws Exception {
        return local(pool, budget, maxFormatRetries, 3);
    }
    private BiologyAgent local(ExecutorService pool, Duration budget, int maxFormatRetries, int maxSectionRetries) throws Exception {
        return new BiologyAgent(pool, builder, new ClassPathResource("prompts/second_biology/analysis-system.txt"), new ClassPathResource("prompts/second_biology/analysis-user.txt"),
                new ClassPathResource("prompts/second_biology/chapter-framework.txt"), new ClassPathResource("prompts/second_biology/evidence-methods.json"), "biology-test-model", tools, budget, new ResearchTrendService(), maxFormatRetries, maxSectionRetries,
                new ClassPathResource("prompts/second_biology/section-recovery.txt"));
    }
    private JsonNode context() {
        String text = REQUEST.get().path("messages").get(1).path("content").asText();
        return JSON.readTree(text.substring(text.indexOf("<collection_evidence>") + "<collection_evidence>".length(), text.indexOf("</collection_evidence>")));
    }
    private JsonNode lastToolResponse() { JsonNode found = null; for (JsonNode row : REQUEST.get().path("messages")) if (row.path("role").asText().equals("tool")) found = JSON.readTree(row.path("content").asText()); return found; }
    private List<SourceResult> sources() {
        var protein = JSON.createObjectNode().put("primaryAccession", "Q96LB1"); protein.putArray("comments").addObject().put("commentType", "FUNCTION").putArray("texts").addObject().put("value", "Actual function annotation");
        var paper = JSON.createObjectNode().put("pmid", "101").put("title", "Actual title").put("rawXml", "<PubmedArticle>original XML</PubmedArticle>"); paper.putArray("abstract").addObject().put("text", "Actual measured phenotype");
        var yearly = JSON.createObjectNode().put("year", 2023).put("count", 3).put("periodComplete", true);
        var zero = JSON.createObjectNode().put("year", 2024).put("count", 0).put("periodComplete", true);
        return List.of(source("uniprot", List.of(protein), JSON.createObjectNode()), source("pubmed", List.of(paper), JSON.createObjectNode()),
                source("pubmed-annual", List.of(yearly, zero), JSON.createObjectNode().put("firstYear", 2023).put("lastYear", 2025)));
    }
    private SourceResult source(String name, List<JsonNode> records, JsonNode metadata) { return new SourceResult(name, SourceStatus.SUCCESS, true, records.size(), records, metadata,
            List.of(new RequestAudit("GET", "http://fixture/?api_key=private-audit-key", null, null, null, 200, "")), List.of()); }

    private static HttpServer server() {
        try { HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.setExecutor(HTTP); server.createContext("/chat/completions", BiologyAgentTest::model); server.createContext("/mcp", BiologyAgentTest::mcp);
            server.createContext("/search", exchange -> { WEB.incrementAndGet(); assertTrue(exchange.getRequestURI().getRawQuery().contains("q=MRGPRX2+endogenous+ligand"));
                send(exchange, 200, "{\"results\":[{\"title\":\"Biology\",\"url\":\"https://example.org/biology\",\"content\":\"Actual snippet\"}],\"unresponsive_engines\":[]}"); });
            server.start(); return server; }
        catch (Exception error) { throw new ExceptionInInitializerError(error); }
    }
    private static void model(HttpExchange exchange) throws java.io.IOException {
        CALLS.incrementAndGet(); JsonNode request = JSON.readTree(exchange.getRequestBody()); REQUEST.set(request); entered.countDown();
        boolean repair = request.path("messages").valueStream().anyMatch(row -> row.path("role").asText().equals("system") && row.path("content").asText().contains("JSON格式修复器"));
        boolean recovery = request.path("messages").valueStream().anyMatch(row -> row.path("role").asText().equals("system") && row.path("content").asText().contains("缺失小节补写员"));
        if (recovery) recoveryEntered.countDown();
        if (recovery && mode.equals("recovery-slow")) try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        if (repair && mode.equals("format-slow")) try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        if (mode.equals("slow")) try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        var response = JSON.createObjectNode().put("id", "fixture").put("object", "chat.completion").put("model", "biology-test-model");
        var choice = response.putArray("choices").addObject().put("index", 0); var message = choice.putObject("message").put("role", "assistant");
        long previous = request.path("messages").valueStream().filter(row -> row.path("role").asText().equals("tool")).count();
        if (!recovery && mode.startsWith("tool-") && (previous == 0 || mode.equals("tool-web") && previous == 1)) {
            String name = mode.startsWith("tool-pubmed") ? "get_pubmed_details" : previous == 0 ? "search_biology_sources" : "read_biology_source";
            String args = mode.startsWith("tool-pubmed") ? "{\"pmids\":[\"101\"]}" : previous == 0 ? "{\"query\":\"endogenous ligand\",\"maxResults\":2}" : "{\"url\":\"https://example.org/biology\"}";
            message.put("content", ""); message.putArray("tool_calls").addObject().put("id", "tool_" + previous).put("type", "function").putObject("function").put("name", name).put("arguments", args); choice.put("finish_reason", "tool_calls");
        } else {
            var answer = JSON.createObjectNode().put("2.1", "功能与通路线索[uniprot:1]。").put("2.2", "表型仍需核验[pubmed:1]。").put("2.3", "年度变化仍需结合文献解释[pubmed-annual:1]。");
            switch (mode) {
                case "numeric" -> answer.put("2.1", "错误数字[1]。"); case "unknown" -> answer.put("2.1", "错误来源[unknown:1]。");
                case "identity-only" -> answer.put("2.1", "仅身份[identity:verified]。"); case "omitted" -> answer.put("2.1", "未提供[pubmed:999]。");
                case "grouped" -> answer.put("2.1", "分组引用【 pubmed：1、uniprot:1 】。");
                case "tool-pubmed" -> answer.put("2.2", "工具已取得摘要[biology-tools:1]。");
                case "tool-web" -> answer.put("2.1", "网页补充线索仍需核验[biology-tools:2]。");
                case "tool-web-failed" -> answer.put("2.1", "联网补查未成功，保留缺口[biology-tools:1]。");
            }
            if (mode.equals("format-bad-reference")) answer.put("2.1", "未取得证据[unknown:999]。");
            if (mode.equals("missing-recover") || mode.equals("format-missing")) answer.remove("2.3");
            if (mode.equals("blank-recover") || mode.startsWith("recovery-") || mode.equals("tool-pubmed-missing")) answer.put("2.3", " ");
            if (mode.equals("null-recover")) answer.putNull("2.3");
            if (mode.equals("object-recover")) answer.putObject("2.3").put("body", "不正确的嵌套结构");
            String content = answer.toString();
            if (mode.startsWith("format-") && (!repair || mode.equals("format-exhaust"))) content = content.substring(0, content.length() - 1);
            else if (repair && mode.equals("format-changed")) { answer.put("2.1", "虚构新内容[uniprot:1]。"); content = answer.toString(); }
            if (mode.equals("fenced")) content = "```json\n" + content + "\n```";
            if (mode.equals("bom")) content = "\uFEFF" + content;
            if (mode.equals("trailing")) content += content;
            if (mode.equals("duplicate-json")) content = "{\"2.1\":\"first\",\"2.1\":\"second\"}";
            if (recovery) content = JSON.createObjectNode().put("2.3", mode.equals("recovery-exhaust") ? "" : mode.equals("recovery-reference") && CALLS.get() == 2
                    ? "无效引用[unknown:999]" : mode.equals("tool-pubmed-missing") ? "补充文献线索[biology-tools:1]。" : "补生成的趋势解读[pubmed-annual:summary]。").toString();
            message.put("content", mode.equals("invalid-json") ? "bad JSON" : mode.equals("empty") ? "" : content); choice.put("finish_reason", mode.equals("truncated") ? "length" : "stop");
        }
        boolean error = mode.equals("error") || recovery && mode.equals("recovery-error");
        send(exchange, error ? 503 : 200, error ? "private-provider-error" : response.toString());
    }
    private static void mcp(HttpExchange exchange) throws java.io.IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody()); String method = request.path("method").asText();
        if (method.equals("notifications/initialized")) { exchange.sendResponseHeaders(202, -1); exchange.close(); return; }
        var response = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", request.path("id").asInt()); var result = response.putObject("result");
        if (method.equals("initialize")) { result.put("protocolVersion", "2025-03-26"); result.putObject("capabilities"); }
        else if (method.equals("tools/list")) {
            var tools = result.putArray("tools"); for (String name : List.of("web_search", "web_fetch")) {
                var tool = tools.addObject().put("name", name); var schema = tool.putObject("inputSchema").put("type", "object"); String field = name.equals("web_search") ? "query" : "url";
                schema.putObject("properties").putObject(field).put("type", "string"); schema.putArray("required").add(field);
            }
        } else if (method.equals("tools/call")) {
            WEB.incrementAndGet();
            if (mode.equals("tool-web-failed")) result.put("isError", true).putArray("content").addObject().put("type", "text").put("text", "private-provider-error");
            else {
                String text = request.path("params").path("name").asText().equals("web_search") ? "{\"results\":[{\"url\":\"https://example.org/biology\",\"title\":\"Actual source\"}]}" : "actual-page-content";
                result.putArray("content").addObject().put("type", "text").put("text", text);
            }
        }
        send(exchange, 200, response.toString());
    }
    private static void send(HttpExchange exchange, int status, String text) throws java.io.IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().set("Content-Type", "application/json");
        try { exchange.sendResponseHeaders(status, bytes.length); try (var out = exchange.getResponseBody()) { out.write(bytes); } }
        catch (java.io.IOException ignored) { exchange.close(); }
    }
}
