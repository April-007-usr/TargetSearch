package com.targetsearch.tools;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.targetsearch.client.PubMedClient;
import com.targetsearch.client.WebFetchClient;
import com.targetsearch.client.WebSearchClient;
import com.targetsearch.client.StepSearchClient;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BiologyToolExecutorTest {
    private static final String BASE = "(\"MRGPRX2\"[Title/Abstract] OR \"MRGX2\"[Title/Abstract])";
    private final JsonMapper json = JsonMapper.builder().build();
    private final PubMedClient pubmed = mock(PubMedClient.class);
    private final ExecutorService source = new CollectionConfiguration().collectionExecutor(1, 1);
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17949", "ENSG00000183695", "Q96LB1", 9606, "Homo sapiens", true, List.of("MRGX2", "mrgprx2"));
    private BiologyToolExecutor tools;
    private final ListAppender<ILoggingEvent> output = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(BiologyToolExecutor.class);

    @BeforeEach void setup() throws Exception {
        tools = new BiologyToolExecutor(pubmed, new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")), source, 6, Duration.ofMillis(300));
        output.list = Collections.synchronizedList(new ArrayList<>()); output.start(); logger.addAppender(output);
        when(pubmed.search(anyString(), anyInt(), any())).thenAnswer(call -> search(call.getArgument(0), true, 2, "101", "102"));
        when(pubmed.fetchDetails(anyList(), any())).thenAnswer(call -> details(call.getArgument(0), true));
    }
    @AfterEach void stop() throws Exception { source.shutdownNow(); assertTrue(source.awaitTermination(3, TimeUnit.SECONDS)); logger.detachAppender(output); output.stop(); }

    @Test void zeroToolCallsAreAllowedAndDefinitionsAreNotExecutedByOpeningASession() {
        var session = tools.open("zero", identity, List.of(), () -> false);
        assertEquals(List.of("search_pubmed", "get_pubmed_details"), Arrays.stream(session.callbacks()).map(callback -> callback.getToolDefinition().name()).toList());
        assertEquals("MODEL_DECIDES", session.availability().path("selection").asText());
        assertEquals(BASE, session.availability().path("baseQuery").asText());
        assertEquals(new BiologyToolExecutor.CallSummary(0, 0, 0), session.summary());
        assertTrue(session.evidence().isEmpty()); assertTrue(session.coverage().isEmpty()); verifyNoInteractions(pubmed);
    }

    @Test void localReaderIsAvailableWithoutStepSearchAndKeepsFullTextOutOfModelInput() throws Exception {
        WebFetchClient fetcher = mock(WebFetchClient.class);
        when(fetcher.configured()).thenReturn(true);
        String url = "https://www.uniprot.org/uniprotkb/Q96LB1/entry";
        var row = json.createObjectNode().put("text", "Actual static content").put("fullText", "Stored full text").put("textTruncated", true);
        row.putObject("_links").putObject("self").put("href", url);
        SourceResult fetched = new SourceResult("web-fetch", SourceStatus.SUCCESS, true, 1, List.of(row), json.createObjectNode(), List.of(), List.of());
        when(fetcher.fetch(eq(url), eq(8000), any())).thenAnswer(call -> {
            assertTrue(Thread.currentThread().getName().startsWith("research-source-")); return fetched;
        });
        BiologyToolExecutor local = new BiologyToolExecutor(pubmed, new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")), source, 6, Duration.ofSeconds(1), null, fetcher, "local");
        var session = local.open("local-read", identity, List.of(), () -> false);
        assertEquals(List.of("search_pubmed", "get_pubmed_details", "read_biology_source"), Arrays.stream(session.callbacks()).map(callback -> callback.getToolDefinition().name()).toList());
        JsonNode result = json.readTree(session.callbacks()[2].call(json.createObjectNode().put("url", url).toString()));
        assertEquals("SUCCESS", result.path("status").asText()); assertTrue(result.path("modelInputLimited").asBoolean());
        assertFalse(result.path("result").path("records").get(0).has("fullText"));
        assertTrue(session.evidence().get(0).records().get(0).path("result").path("records").get(0).has("fullText"));
        assertTrue(json.readTree(session.callbacks()[2].call(json.createObjectNode().put("url", url).toString())).path("cached").asBoolean());
        verify(fetcher, times(1)).fetch(eq(url), eq(8000), any()); verifyNoInteractions(pubmed);
    }

    @Test void localReaderRejectsUnknownUrlsBeforeAccessingTheClient() throws Exception {
        WebFetchClient fetcher = mock(WebFetchClient.class); when(fetcher.configured()).thenReturn(true);
        BiologyToolExecutor local = new BiologyToolExecutor(pubmed, new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")), source, 6, Duration.ofSeconds(1), null, fetcher, "local");
        var session = local.open("unknown-url", identity, List.of(), () -> false);
        assertEquals("INVALID_ARGUMENT", json.readTree(session.callbacks()[2].call("{\"url\":\"https://unknown.example/page\"}")).path("reason").asText());
        verify(fetcher, never()).fetch(anyString(), anyInt(), any());
    }

    @Test void searxngSearchFeedsRealUrlsToLocalReaderCachesWithinTaskAndKeepsRawResponseOutOfModel() throws Exception {
        WebSearchClient searcher = mock(WebSearchClient.class); WebFetchClient fetcher = mock(WebFetchClient.class);
        StepSearchClient step = mock(StepSearchClient.class);
        when(searcher.configured()).thenReturn(true); when(fetcher.configured()).thenReturn(true);
        String url = "https://example.org/research";
        var row = json.createObjectNode().put("title", "Measured biology").put("url", url).put("text", "Actual snippet");
        row.putArray("sourceUrls").add(url); row.putObject("_links").putObject("self").put("href", url);
        var metadata = json.createObjectNode(); metadata.putObject("rawResponse").put("original", "retained outside model");
        SourceResult searched = new SourceResult("web-search", SourceStatus.SUCCESS, true, 1, List.of(row), metadata, List.of(), List.of());
        when(searcher.search(eq("MRGPRX2 tissue"), eq(5), any())).thenAnswer(call -> {
            assertTrue(Thread.currentThread().getName().startsWith("research-source-")); return searched;
        });
        when(fetcher.fetch(eq(url), eq(8000), any())).thenReturn(new SourceResult("web-fetch", SourceStatus.SUCCESS, true, 1,
                List.of(json.createObjectNode().put("text", "Actual page")), json.createObjectNode(), List.of(), List.of()));
        var local = new BiologyToolExecutor(pubmed, new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")),
                source, 6, Duration.ofSeconds(1), step, fetcher, "local", searcher, "searxng");
        var session = local.open("self-search", identity, List.of(), () -> false);
        assertEquals("searxng", session.availability().path("webSearchProvider").asText());
        assertTrue(session.availability().path("webSearchConfigured").asBoolean());
        JsonNode result = call(session, 2, "{\"query\":\"tissue\"}");
        assertEquals("SUCCESS", result.path("status").asText());
        assertFalse(result.path("result").path("metadata").has("rawResponse"));
        assertTrue(session.evidence().get(0).records().get(0).path("result").path("metadata").has("rawResponse"));
        assertTrue(call(session, 2, "{\"query\":\"tissue\"}").path("cached").asBoolean());
        assertEquals("SUCCESS", call(session, 3, "{\"url\":\"" + url + "\"}").path("status").asText());
        var second = local.open("other-task", identity, List.of(), () -> false);
        assertEquals("INVALID_ARGUMENT", call(second, 3, "{\"url\":\"" + url + "\"}").path("reason").asText());
        call(second, 2, "{\"query\":\"tissue\"}");
        verify(searcher, times(2)).search(eq("MRGPRX2 tissue"), eq(5), any());
        verify(fetcher, times(1)).fetch(eq(url), eq(8000), any());
        verify(step, never()).search(anyString(), anyInt(), any()); verify(step, never()).fetch(anyString(), anyInt(), any());
    }

    @Test void failedOrDisabledLocalSearchNeverFallsBackToStepSearch() throws Exception {
        WebSearchClient searcher = mock(WebSearchClient.class); StepSearchClient step = mock(StepSearchClient.class);
        when(searcher.configured()).thenReturn(true); when(step.configured()).thenReturn(true);
        when(searcher.search(anyString(), anyInt(), any())).thenReturn(new SourceResult("web-search", SourceStatus.FAILED, false, -1,
                List.of(), json.createObjectNode(), List.of(), List.of("backend unavailable")));
        var local = new BiologyToolExecutor(pubmed, new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")),
                source, 6, Duration.ofSeconds(1), step, null, "local", searcher, "searxng");
        var session = local.open("failure", identity, List.of(), () -> false);
        assertEquals("FAILED", call(session, 2, "{\"query\":\"tissue\"}").path("status").asText());
        verify(step, never()).search(anyString(), anyInt(), any());
        when(searcher.configured()).thenReturn(false);
        var disabled = local.open("disabled", identity, List.of(), () -> false);
        assertEquals(2, disabled.callbacks().length); assertFalse(disabled.availability().path("webSearchConfigured").asBoolean());
    }

    @Test void freshSearchIsAnchoredToIdentityAndOnlyReturnedCandidatesCanBeFetchedOnSourceWorkers() {
        when(pubmed.search(anyString(), anyInt(), any())).thenAnswer(call -> {
            assertTrue(Thread.currentThread().getName().startsWith("research-source-"));
            return search(call.getArgument(0), true, 2, "101", "102");
        });
        when(pubmed.fetchDetails(anyList(), any())).thenAnswer(call -> {
            assertTrue(Thread.currentThread().getName().startsWith("research-source-")); return details(call.getArgument(0), true);
        });
        var session = tools.open("fresh", identity, List.of(), () -> false);
        JsonNode searched = call(session, 0, "{\"query\":\"knockout OR mutation\",\"maxResults\":5}");
        assertEquals("SUCCESS", searched.path("status").asText());
        verify(pubmed).search(eq("(" + BASE + ") AND (knockout OR mutation)"), eq(5), any());
        JsonNode result = call(session, 1, "{\"pmids\":[\"102\",\"101\"]}");
        assertEquals("biology-tools:2", result.path("evidenceId").asText());
        assertEquals("102", result.path("result").path("records").get(0).path("pmid").asText());
        assertEquals("Actual abstract 102", result.path("result").path("records").get(0).path("abstract").get(0).path("text").asText());
        assertFalse(result.path("result").has("requests")); assertFalse(result.path("result").path("records").get(0).has("rawXml"));
        assertTrue(session.evidence().get(0).records().get(1).path("result").path("records").get(0).has("rawXml"));
        assertEquals(Set.of("pubmed:1", "biology-tools:1", "biology-tools:2"), session.references(Set.of("pubmed:1")));
        assertEquals(new BiologyToolExecutor.CallSummary(2, 2, 0), session.summary()); assertLogPairs(2);
    }

    @Test void initialCandidateAndArticleCachesAreReusedAndAuditIndicesAreLocalToTheSelectedSubset() {
        SourceResult search = search(BASE, true, 3, "101", "102", "103");
        SourceResult details = details(List.of("101", "102", "103"), true);
        String original = json.writeValueAsString(List.of(search, details));
        var session = tools.open("cache", identity, List.of(search, details), () -> false);
        JsonNode prefix = call(session, 0, "{\"query\":\"\",\"maxResults\":1}");
        assertTrue(prefix.path("cached").asBoolean()); assertFalse(prefix.path("complete").asBoolean());
        assertEquals(3, prefix.path("result").path("total").asLong());
        // 请求小前缀不能丢弃缓存中原来的完整候选清单。
        assertTrue(call(session, 0, "{\"query\":\"\",\"maxResults\":3}").path("cached").asBoolean());
        JsonNode selected = call(session, 1, "{\"pmids\":[\"103\",\"101\"]}");
        assertTrue(selected.path("cached").asBoolean());
        JsonNode raw = session.evidence().get(0).records().get(2).path("result");
        assertEquals(2, raw.path("requests").size());
        assertEquals(0, raw.path("records").get(0).path("requestIndex").asInt());
        assertTrue(raw.path("requests").get(0).path("url").asText().endsWith("id=103"));
        assertEquals(1, raw.path("records").get(1).path("requestIndex").asInt());
        assertEquals(original, json.writeValueAsString(List.of(search, details))); verifyNoInteractions(pubmed);
    }

    @Test void mixedCachedAndFreshDetailsOnlyFetchMissingIdsAndPreserveAllAuditsInRequestedOrder() {
        var session = tools.open("mixed", identity, List.of(search(BASE, true, 3, "101", "102", "103"), details(List.of("101"), true)), () -> false);
        JsonNode result = call(session, 1, "{\"pmids\":[\"103\",\"101\",\"102\"]}");
        verify(pubmed).fetchDetails(eq(List.of("103", "102")), any());
        assertFalse(result.path("cached").asBoolean()); assertTrue(result.path("complete").asBoolean());
        JsonNode raw = session.evidence().get(0).records().get(0).path("result");
        assertEquals(List.of("103", "101", "102"), raw.path("records").valueStream().map(row -> row.path("pmid").asText()).toList());
        assertEquals(3, raw.path("requests").size());
        for (JsonNode row : raw.path("records")) assertTrue(raw.path("requests").get(row.path("requestIndex").asInt()).path("url").asText().endsWith("id=" + row.path("pmid").asText()));
        assertTrue(call(session, 1, "{\"pmids\":[\"103\",\"101\"]}").path("cached").asBoolean());
        verify(pubmed, times(1)).fetchDetails(anyList(), any());
    }

    @Test void failedFreshDetailsStillRetainCachedAndActuallyReturnedRecordsAndTheFailedRequestAudit() {
        SourceResult partial = details(List.of("102"), false);
        when(pubmed.fetchDetails(anyList(), any())).thenReturn(partial);
        var session = tools.open("partial", identity, List.of(search(BASE, true, 3, "101", "102", "103"), details(List.of("101"), true)), () -> false);
        JsonNode response = call(session, 1, "{\"pmids\":[\"101\",\"102\",\"103\"]}");
        assertEquals("FAILED", response.path("status").asText());
        assertEquals(2, response.path("result").path("records").size()); assertFalse(session.evidence().get(0).complete());
        assertTrue(session.evidence().get(0).records().get(0).path("result").path("requests").get(1).path("url").asText().endsWith("id=missing"));
    }

    @Test void malformedOrOutOfScopeArgumentsFailWithoutNetworkOrPersistingRawArguments() {
        var session = tools.open("invalid", identity, List.of(search(BASE, true, 1, "101")), () -> false);
        for (String input : List.of("{", "null", "{\"query\":\") OR cancer OR (\"}", "{\"query\":\"x\",\"maxResults\":1.5}", "{\"query\":\"x\",\"endpoint\":\"private-secret\"}")) {
            JsonNode response = call(session, 0, input); assertEquals("INVALID_ARGUMENT", response.path("reason").asText()); assertTrue(response.path("arguments").isEmpty());
        }
        JsonNode response = call(session, 1, "{\"pmids\":[\"999\"]}");
        assertEquals("INVALID_ARGUMENT", response.path("reason").asText());
        assertFalse(session.evidence().toString().contains("private-secret")); verifyNoInteractions(pubmed); assertLogPairs(6);
    }

    @Test void validatesArrayTypesUniquenessBoundsAndBalancedQuerySyntax() {
        List<String> invalidDetails = List.of("{\"pmids\":[]}", "{\"pmids\":[101]}", "{\"pmids\":[\"101\",\"101\"]}", "{\"pmids\":\"101\"}");
        for (String input : invalidDetails) assertEquals("INVALID_ARGUMENT", call(tools.open("invalid-array", identity, List.of(), () -> false), 1, input).path("reason").asText());
        for (String query : List.of("\"unclosed", "(unclosed", "a[Title", "a\\b", "a\nb", "x".repeat(151))) {
            assertEquals("INVALID_ARGUMENT", call(tools.open("invalid-query", identity, List.of(), () -> false), 0, json.createObjectNode().put("query", query).toString()).path("reason").asText());
        }
        verifyNoInteractions(pubmed);
    }

    @Test void sessionsDoNotShareCandidatesOrCacheEntries() {
        var first = tools.open("one", identity, List.of(), () -> false);
        call(first, 0, "{\"query\":\"\"}");
        var second = tools.open("two", identity, List.of(), () -> false);
        assertEquals("INVALID_ARGUMENT", call(second, 1, "{\"pmids\":[\"101\"]}").path("reason").asText());
        assertTrue(first.evidence().get(0).complete()); assertFalse(second.evidence().get(0).complete());
    }

    @Test void oversizedModelViewIsStatusOnlyWhileFullEvidenceAndReadOnlySnapshotsRemainAvailable() {
        SourceResult article = details(List.of("101"), true);
        ((tools.jackson.databind.node.ObjectNode) article.records().get(0).path("abstract").get(0)).put("text", "X".repeat(30000));
        var session = tools.open("large", identity, List.of(article), () -> false);
        JsonNode response = call(session, 1, "{\"pmids\":[\"101\"]}");
        assertTrue(response.path("modelInputLimited").asBoolean()); assertFalse(response.has("result"));
        SourceResult exported = session.evidence().get(0);
        assertEquals(30000, exported.records().get(0).path("result").path("records").get(0).path("abstract").get(0).path("text").asText().length());
        ((tools.jackson.databind.node.ObjectNode) exported.records().get(0)).remove("result");
        assertTrue(session.evidence().get(0).records().get(0).has("result")); assertTrue(session.coverage().get(0).limited());
    }

    @Test void budgetExceededHasPairedLogsAndDoesNotExecuteAnotherQuery() throws Exception {
        BiologyToolExecutor limited = new BiologyToolExecutor(pubmed, new BiologyToolCatalog(new ClassPathResource("tools/biology-tools.json")), source, 1, Duration.ofMillis(300));
        var session = limited.open("budget", identity, List.of(search(BASE, true, 2, "101", "102")), () -> false);
        call(session, 0, "{\"query\":\"\"}");
        assertThrows(BiologyToolExecutor.ToolBudgetExceeded.class, () -> session.callbacks()[0].call("{\"query\":\"\"}"));
        assertTrue(session.limitReached()); assertEquals(new BiologyToolExecutor.CallSummary(2, 1, 1), session.summary()); assertLogPairs(2); verifyNoInteractions(pubmed);
    }

    @Test void cancellationPreventsCachedExecutionAndHasPairedLogs() {
        var session = tools.open("cancelled", identity, List.of(search(BASE, true, 2, "101", "102")), () -> true);
        assertThrows(CancellationException.class, () -> session.callbacks()[0].call("{\"query\":\"\"}"));
        assertEquals(new BiologyToolExecutor.CallSummary(1, 0, 0), session.summary()); assertLogPairs(1); verifyNoInteractions(pubmed);
    }

    @Test void logicalCancellationInterruptsInFlightClientAndDoesNotWriteLateEvidence() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        when(pubmed.search(anyString(), anyInt(), any())).thenAnswer(call -> {
            entered.countDown(); try { new CountDownLatch(1).await(); return search(BASE, true, 0); }
            catch (InterruptedException error) { interrupted.countDown(); throw new CancellationException(); }
        });
        AtomicBoolean cancelled = new AtomicBoolean();
        var session = tools.open("cancel-live", identity, List.of(), cancelled::get);
        ExecutorService model = Executors.newSingleThreadExecutor();
        try {
            Future<String> call = model.submit(() -> session.callbacks()[0].call("{\"query\":\"\"}"));
            assertTrue(entered.await(2, TimeUnit.SECONDS)); cancelled.set(true);
            assertInstanceOf(CancellationException.class, assertThrows(ExecutionException.class, () -> call.get(2, TimeUnit.SECONDS)).getCause());
            assertTrue(interrupted.await(2, TimeUnit.SECONDS)); assertTrue(session.evidence().isEmpty()); assertLogPairs(1);
        } finally { model.shutdownNow(); }
    }

    @Test void timeoutInterruptsSourceAndReturnsAuditableFailureWithNoRetry() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        when(pubmed.search(anyString(), anyInt(), any())).thenAnswer(call -> {
            try { new CountDownLatch(1).await(); return search(BASE, true, 0); }
            catch (InterruptedException error) { interrupted.countDown(); throw new CancellationException(); }
        });
        var session = tools.open("timeout", identity, List.of(), () -> false);
        assertEquals("TIMEOUT", call(session, 0, "{\"query\":\"\"}").path("reason").asText());
        assertTrue(interrupted.await(2, TimeUnit.SECONDS)); assertFalse(session.evidence().get(0).complete()); verify(pubmed).search(anyString(), anyInt(), any()); assertLogPairs(1);
    }

    @Test void fullPoolReturnsRejectionWithoutMovingHttpToTheCallerThread() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        source.submit(() -> { entered.countDown(); release.await(); return null; }); assertTrue(entered.await(2, TimeUnit.SECONDS)); source.submit(() -> null);
        try {
            var session = tools.open("busy", identity, List.of(), () -> false);
            assertEquals("EXECUTOR_REJECTED", call(session, 0, "{\"query\":\"\"}").path("reason").asText()); verifyNoInteractions(pubmed); assertLogPairs(1);
        } finally { release.countDown(); }
    }

    @Test void unexpectedClientErrorsHavePairedLogsAndDoNotExposeExceptionBodies() {
        when(pubmed.search(anyString(), anyInt(), any())).thenThrow(new IllegalStateException("private-secret"));
        var session = tools.open("exception", identity, List.of(), () -> false);
        assertEquals("EXECUTION_FAILED", call(session, 0, "{\"query\":\"\"}").path("reason").asText());
        assertFalse(session.evidence().toString().contains("private-secret"));
        assertFalse(messages().stream().anyMatch(text -> text.contains("private-secret"))); assertLogPairs(1);
    }

    private JsonNode call(BiologyToolExecutor.Session session, int tool, String arguments) { return json.readTree(session.callbacks()[tool].call(arguments)); }
    private List<String> messages() { synchronized (output.list) { return output.list.stream().map(ILoggingEvent::getFormattedMessage).toList(); } }
    private void assertLogPairs(int count) {
        assertEquals(count, messages().stream().filter(text -> text.startsWith("生物学工具开始 ")).count());
        assertEquals(count, messages().stream().filter(text -> text.startsWith("生物学工具结束 ")).count());
    }
    private SourceResult search(String query, boolean complete, long total, String... ids) {
        var metadata = json.createObjectNode().put("query", query).put("sort", "relevance").put("maxResults", ids.length);
        metadata.putArray("pages").addObject().put("raw", "not for model");
        return new SourceResult("pubmed-search", total == 0 ? SourceStatus.NO_HITS : SourceStatus.SUCCESS, complete, total,
                Arrays.stream(ids).<JsonNode>map(id -> json.createObjectNode().put("pmid", id)).toList(), metadata, List.of(), List.of());
    }
    private SourceResult details(List<String> ids, boolean complete) {
        List<JsonNode> rows = new ArrayList<>(); List<RequestAudit> audits = new ArrayList<>();
        for (String id : ids) {
            var row = json.createObjectNode().put("pmid", id).put("title", "Actual title " + id).put("rawXml", "<PubmedArticle>original " + id + "</PubmedArticle>").put("requestIndex", audits.size());
            row.putArray("abstract").addObject().put("text", "Actual abstract " + id); rows.add(row);
            audits.add(audit(id, 200));
        }
        if (!complete) audits.add(audit("missing", 503));
        return new SourceResult("pubmed", complete ? SourceStatus.SUCCESS : SourceStatus.FAILED, complete, ids.size(), List.copyOf(rows),
                json.createObjectNode(), List.copyOf(audits), complete ? List.of() : List.of("部分详情未取得"));
    }
    private RequestAudit audit(String id, int status) { return new RequestAudit("GET", "http://fixture/efetch?db=pubmed&id=" + id, null, Instant.now(), Instant.now(), status, ""); }
}
