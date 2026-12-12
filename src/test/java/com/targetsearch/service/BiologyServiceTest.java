package com.targetsearch.service;

import com.sun.net.httpserver.HttpServer;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.client.PubMedClient;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BiologyServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final PubMedClient pubmed = mock(PubMedClient.class);
    private final ExecutorService workflow = Executors.newSingleThreadExecutor();
    private ExecutorService source = new CollectionConfiguration().collectionExecutor(2, 4);
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17949", "ENSG00000183695", "Q96LB1",
            9606, "Homo sapiens", true, List.of("MRGX2", "mrgprx2"));

    @BeforeEach void setup() {
        when(pubmed.collectAnnualCounts(anyString(), any())).thenReturn(annual());
        when(pubmed.search(anyString(), anyInt(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 2, "101", "102"));
        when(pubmed.fetchDetails(anyList(), any())).thenAnswer(call -> details(call.getArgument(0)));
    }

    @AfterEach void stop() throws Exception {
        workflow.shutdownNow(); source.shutdownNow();
        assertTrue(workflow.awaitTermination(3, TimeUnit.SECONDS));
        assertTrue(source.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test void reusesSharedIdentityAndUniProtEvidenceWithoutMutationAndReturnsDeterministicSources() {
        SourceResult hgnc = result("hgnc", true, SourceStatus.SUCCESS, 1, json.createObjectNode().put("symbol", "MRGPRX2"));
        var protein = json.createObjectNode().put("primaryAccession", "Q96LB1");
        protein.putArray("comments").addObject().put("commentType", "FUNCTION").putArray("texts").addObject().put("value", "Raw function");
        SourceResult uniprot = result("uniprot", true, SourceStatus.SUCCESS, 1, protein);
        SourceResult rawSearch = search(true, SourceStatus.SUCCESS, 2, "101", "102");
        when(pubmed.search(anyString(), anyInt(), any())).thenReturn(rawSearch);
        String before = json.writeValueAsString(List.of(hgnc, uniprot, rawSearch));
        CollectionResult collected = service().collectAfterIdentity("mrgx2", "biology-task",
                new TargetIdentityResolver.Resolved(identity, List.of(hgnc, uniprot), ""), () -> false);
        assertEquals("biology-task", collected.requestId()); assertEquals("MRGPRX2", collected.target());
        assertEquals(identity, collected.identity()); assertEquals("COLLECTED", collected.status());
        assertEquals(List.of("hgnc", "uniprot", "pubmed-annual", "pubmed-search", "pubmed"), collected.sources().stream().map(SourceResult::source).toList());
        assertSame(uniprot, collected.sources().get(1)); assertNull(collected.analysis());
        assertEquals(before, json.writeValueAsString(List.of(hgnc, uniprot, rawSearch)));
        String expected = "(\"MRGPRX2\"[Title/Abstract] OR \"MRGX2\"[Title/Abstract])";
        verify(pubmed).collectAnnualCounts(eq(expected), any());
        verify(pubmed).search(eq(expected), eq(20), any());
        verify(pubmed).fetchDetails(eq(List.of("101", "102")), any());
        assertEquals(expected, get(collected, "pubmed").metadata().path("biologyQuery").path("query").asText());
        assertTrue(collected.limitations().stream().anyMatch(note -> note.contains("尚未专门系统采集")));
    }

    @Test void searchAndAnnualCountsRunConcurrentlyAndDetailsStartBeforeSlowAnnualCountsFinish() throws Exception {
        CountDownLatch annualEntered = new CountDownLatch(1), detailsEntered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(pubmed.collectAnnualCounts(anyString(), any())).thenAnswer(call -> {
            assertSourceThread(); annualEntered.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS)); return annual();
        });
        when(pubmed.search(anyString(), anyInt(), any())).thenAnswer(call -> {
            assertSourceThread(); assertTrue(annualEntered.await(2, TimeUnit.SECONDS)); return search(true, SourceStatus.SUCCESS, 1, "101");
        });
        when(pubmed.fetchDetails(anyList(), any())).thenAnswer(call -> {
            assertSourceThread(); detailsEntered.countDown(); return details(call.getArgument(0));
        });
        Future<CollectionResult> collected = workflow.submit(() -> service().collect(identity));
        try {
            assertTrue(detailsEntered.await(2, TimeUnit.SECONDS)); assertFalse(collected.isDone());
        } finally { release.countDown(); }
        assertEquals("COLLECTED", collected.get(3, TimeUnit.SECONDS).status());
    }

    @Test void worksWithOneSourceWorkerAndOneQueueSlotWithoutWaitingForItsOwnChildren() throws Exception {
        source.shutdownNow(); source = new CollectionConfiguration().collectionExecutor(1, 1);
        CollectionResult collected = workflow.submit(() -> service().collect(identity)).get(3, TimeUnit.SECONDS);
        assertEquals("COLLECTED", collected.status()); assertEquals(2, get(collected, "pubmed").records().size());
    }

    @Test void annualFailurePreservesMissingYearsAndOtherBranchesWithoutZeroFilling() {
        var metadata = json.createObjectNode(); metadata.putArray("missingYears").add(2024).add(2025);
        SourceResult failedAnnual = new SourceResult("pubmed-annual", SourceStatus.FAILED, false, 25,
                annual().records(), metadata, List.of(), List.of("年度查询失败"));
        when(pubmed.collectAnnualCounts(anyString(), any())).thenReturn(failedAnnual);
        CollectionResult collected = service().collect(identity);
        assertEquals("PARTIAL", collected.status()); assertEquals(1, get(collected, "pubmed-annual").records().size());
        assertEquals("[2024,2025]", get(collected, "pubmed-annual").metadata().path("missingYears").toString());
        assertEquals(2, get(collected, "pubmed").records().size());
    }

    @Test void failedOrTruncatedSearchStillEnrichesKnownPmidsButRemainsPartial() {
        for (SourceStatus status : List.of(SourceStatus.SUCCESS, SourceStatus.FAILED)) {
            when(pubmed.search(anyString(), anyInt(), any())).thenReturn(search(false, status, 100, "101", "102"));
            CollectionResult collected = service().collect(identity);
            assertEquals("PARTIAL", collected.status()); assertEquals(100, get(collected, "pubmed-search").total());
            assertEquals(2, get(collected, "pubmed").records().size()); assertTrue(get(collected, "pubmed").complete());
        }
    }

    @Test void emptySearchDoesNotInventAnEfetchQueryOrDetailsNoHitsSource() {
        when(pubmed.search(anyString(), anyInt(), any())).thenReturn(search(true, SourceStatus.NO_HITS, 0));
        CollectionResult collected = service().collect(identity);
        assertEquals("COLLECTED", collected.status()); assertEquals(2, collected.sources().size());
        assertFalse(collected.sources().stream().anyMatch(item -> item.source().equals("pubmed")));
        assertTrue(collected.limitations().stream().anyMatch(note -> note.contains("未执行EFetch")));
        verify(pubmed, never()).fetchDetails(anyList(), any());
    }

    @Test void failedEmptySearchRetainsAnnualCountsAndDoesNotFetchDetails() {
        when(pubmed.search(anyString(), anyInt(), any())).thenReturn(search(false, SourceStatus.FAILED, -1));
        CollectionResult collected = service().collect(identity);
        assertEquals("PARTIAL", collected.status()); assertTrue(get(collected, "pubmed-annual").complete());
        verify(pubmed, never()).fetchDetails(anyList(), any());
    }

    @Test void failedDetailsRetainPartialRecordsAuditsAndSuccessfulSources() {
        SourceResult raw = details(List.of("101"));
        RequestAudit audit = new RequestAudit("GET", "http://fixture/efetch?db=pubmed&id=101,102", null, Instant.now(), Instant.now(), 200, "");
        when(pubmed.fetchDetails(anyList(), any())).thenReturn(new SourceResult("pubmed", SourceStatus.FAILED, false, 2,
                raw.records(), json.createObjectNode(), List.of(audit), List.of("详情缺失")));
        CollectionResult collected = service().collect(identity);
        assertEquals("PARTIAL", collected.status()); assertEquals(1, get(collected, "pubmed").records().size());
        assertEquals(audit, get(collected, "pubmed").requests().get(0));
        assertEquals(2, get(collected, "pubmed-search").records().size());
    }

    @Test void exceptionsAreSanitizedAndDoNotDiscardOtherSourcesOrRetry() {
        when(pubmed.collectAnnualCounts(anyString(), any())).thenThrow(new IllegalStateException("private-secret"));
        when(pubmed.fetchDetails(anyList(), any())).thenThrow(new IllegalArgumentException("private-secret"));
        CollectionResult collected = service().collect(identity);
        assertEquals("PARTIAL", collected.status()); assertTrue(get(collected, "pubmed-search").complete());
        assertEquals(SourceStatus.FAILED, get(collected, "pubmed").status()); assertFalse(collected.toString().contains("private-secret"));
        verify(pubmed).collectAnnualCounts(anyString(), any()); verify(pubmed).fetchDetails(anyList(), any());
    }

    @Test void invalidCandidatePmidsDoNotReachDetailsAndSearchRecordsRemainAvailableForDiagnosis() {
        when(pubmed.search(anyString(), anyInt(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 1, "101 OR 102"));
        CollectionResult collected = service().collect(identity);
        assertEquals("PARTIAL", collected.status()); assertEquals("INVALID_SEARCH_RECORDS", get(collected, "pubmed").metadata().path("failureReason").asText());
        assertEquals(1, get(collected, "pubmed-search").records().size());
        verify(pubmed, never()).fetchDetails(anyList(), any());
    }

    @Test void aliasesAreBoundedDeduplicatedAndCannotInjectQuerySyntaxOrSilentlyExceedTheQueryLimit() {
        List<String> aliases = new ArrayList<>(Arrays.asList("mrgprx2", "MRGX2", "mrgx2", "X\" OR cancer", null, "a".repeat(81)));
        for (int i = 1; i <= 12; i++) aliases.add("ALIAS" + i);
        Identity aliased = new Identity(identity.symbol(), identity.hgncId(), identity.ensemblGeneId(), identity.uniprotAccession(), 9606,
                identity.organism(), true, aliases);
        CollectionResult collected = service().collect(aliased);
        JsonNode plan = get(collected, "pubmed-search").metadata().path("biologyQuery");
        assertEquals(8, plan.path("acceptedTerms").size()); assertEquals(3, plan.path("invalidAliases").asInt());
        assertEquals(2, plan.path("duplicateAliases").asInt()); assertEquals(6, plan.path("limitedAliases").asInt());
        assertEquals("notRestricted", plan.path("speciesScope").asText());
        assertFalse(plan.path("query").asText().contains("cancer")); assertTrue(plan.path("query").asText().length() <= 1000);
        assertTrue(collected.limitations().stream().anyMatch(note -> note.contains("部分别名")));
    }

    @Test void unresolvedIdentityStopsBeforeSubmissionAndPreservesDiagnostics() {
        SourceResult hgnc = result("hgnc", false, SourceStatus.FAILED, -1);
        CollectionResult collected = service().collectAfterIdentity("unknown", "task-x",
                new TargetIdentityResolver.Resolved(null, List.of(hgnc), "身份不明确"), () -> false);
        assertEquals("IDENTITY_UNRESOLVED", collected.status()); assertNull(collected.identity());
        assertEquals(List.of(hgnc), collected.sources()); verifyNoInteractions(pubmed);
    }

    @Test void rejectsInvalidIdentityAndConfigurationBeforeSourceCalls() {
        Identity mouse = new Identity("Mrgprx2", "", "", "Q96LB1", 10090, "Mus musculus", true, List.of());
        Identity unreviewed = new Identity("MRGPRX2", "", "", "Q96LB1", 9606, "Homo sapiens", false, List.of());
        assertThrows(IllegalArgumentException.class, () -> service().collect(mouse));
        assertThrows(IllegalArgumentException.class, () -> service().collect(unreviewed));
        assertThrows(IllegalArgumentException.class, () -> new BiologyService(pubmed, source, 0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new BiologyService(pubmed, source, 101, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new BiologyService(pubmed, source, 20, Duration.ZERO));
        verifyNoInteractions(pubmed);
    }

    @Test void fullPoolRejectsSourcesWithoutExecutingOnTheCallingThread() throws Exception {
        source.shutdownNow(); source = new CollectionConfiguration().collectionExecutor(1, 1);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        source.submit(() -> { entered.countDown(); release.await(); return null; });
        assertTrue(entered.await(2, TimeUnit.SECONDS)); source.submit(() -> null);
        try {
            CollectionResult collected = service().collect(identity);
            assertEquals("PARTIAL", collected.status()); assertEquals(2, collected.sources().size());
            assertTrue(collected.sources().stream().allMatch(item -> item.metadata().path("failureReason").asText().equals("EXECUTOR_REJECTED")));
            verifyNoInteractions(pubmed);
        } finally { release.countDown(); }
    }

    @Test void rejectedDetailsKeepBothCompletedParentSources() {
        source.shutdownNow(); AtomicInteger submitted = new AtomicInteger();
        source = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4)) {
            @Override public void execute(Runnable task) {
                if (submitted.incrementAndGet() == 3) throw new RejectedExecutionException("fixture");
                super.execute(task);
            }
        };
        CollectionResult collected = service().collect(identity);
        assertEquals("PARTIAL", collected.status()); assertTrue(get(collected, "pubmed-annual").complete());
        assertTrue(get(collected, "pubmed-search").complete());
        assertEquals("EXECUTOR_REJECTED", get(collected, "pubmed").metadata().path("failureReason").asText());
        verify(pubmed, never()).fetchDetails(anyList(), any());
    }

    @Test void cancellationBeforeStartDoesNotTouchAnyClient() {
        assertThrows(CancellationException.class, () -> service().collect(identity, "cancel-me", () -> true));
        verifyNoInteractions(pubmed);
    }

    @Test void logicalCancellationInterruptsBothActiveCallsAndDoesNotScheduleDetails() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), interrupted = new CountDownLatch(2);
        when(pubmed.collectAnnualCounts(anyString(), any())).thenAnswer(call -> block(entered, interrupted));
        when(pubmed.search(anyString(), anyInt(), any())).thenAnswer(call -> block(entered, interrupted));
        AtomicBoolean cancelled = new AtomicBoolean();
        Future<CollectionResult> collected = workflow.submit(() -> service().collect(identity, "cancel-me", cancelled::get));
        assertTrue(entered.await(2, TimeUnit.SECONDS)); cancelled.set(true);
        ExecutionException error = assertThrows(ExecutionException.class, () -> collected.get(3, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause()); assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        verify(pubmed, never()).fetchDetails(anyList(), any());
    }

    @Test void cancellationDuringDetailsInterruptsTheInFlightRequest() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        when(pubmed.fetchDetails(anyList(), any())).thenAnswer(call -> block(entered, interrupted));
        AtomicBoolean cancelled = new AtomicBoolean();
        Future<CollectionResult> collected = workflow.submit(() -> service().collect(identity, "cancel-details", cancelled::get));
        assertTrue(entered.await(2, TimeUnit.SECONDS)); cancelled.set(true);
        ExecutionException error = assertThrows(ExecutionException.class, () -> collected.get(3, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause()); assertTrue(interrupted.await(2, TimeUnit.SECONDS));
    }

    @Test void clientCancellationPropagatesInsteadOfBecomingAnOrdinaryFailure() {
        when(pubmed.search(anyString(), anyInt(), any())).thenThrow(new CancellationException("cancel"));
        assertThrows(CancellationException.class, () -> service().collect(identity));
    }

    @Test void shutdownOfPoolWithQueuedAnnualTaskDoesNotHang() throws Exception {
        source.shutdownNow(); source = new CollectionConfiguration().collectionExecutor(1, 1);
        CountDownLatch entered = new CountDownLatch(1);
        source.submit(() -> { entered.countDown(); new CountDownLatch(1).await(); return null; });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        Future<CollectionResult> collected = workflow.submit(() -> service().collect(identity));
        awaitQueuedTask(); source.shutdownNow();
        assertEquals("PARTIAL", collected.get(3, TimeUnit.SECONDS).status()); verifyNoInteractions(pubmed);
    }

    @Test void deadlineCancelsQueuedWorkAndReturnsExplicitTimeoutWithoutStartingItLater() throws Exception {
        source.shutdownNow(); source = new CollectionConfiguration().collectionExecutor(1, 1);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        source.submit(() -> { entered.countDown(); release.await(); return null; });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        try {
            CollectionResult collected = new BiologyService(pubmed, source, 20, Duration.ofMillis(100)).collect(identity);
            assertEquals("PARTIAL", collected.status());
            assertEquals("COLLECTION_TIMEOUT", get(collected, "pubmed-annual").metadata().path("failureReason").asText());
            verifyNoInteractions(pubmed);
        } finally { release.countDown(); }
    }

    @Test void deadlineDuringDetailsPreservesSearchAndAnnualResults() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        when(pubmed.fetchDetails(anyList(), any())).thenAnswer(call -> block(entered, interrupted));
        CollectionResult collected = new BiologyService(pubmed, source, 20, Duration.ofMillis(250)).collect(identity);
        assertEquals("PARTIAL", collected.status()); assertTrue(get(collected, "pubmed-search").complete());
        assertTrue(get(collected, "pubmed-annual").complete());
        assertEquals("COLLECTION_TIMEOUT", get(collected, "pubmed").metadata().path("failureReason").asText());
        assertTrue(entered.await(1, TimeUnit.SECONDS)); assertTrue(interrupted.await(2, TimeUnit.SECONDS));
    }

    @Test void integratesRealPubmedClientWithLocalApiUsingTheSameQueryAndPreservingRawXmlAndAudits() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpThreads = Executors.newFixedThreadPool(2);
        List<String> terms = new CopyOnWriteArrayList<>(); AtomicInteger fetches = new AtomicInteger();
        server.setExecutor(httpThreads);
        server.createContext("/", exchange -> {
            Map<String, String> args = new HashMap<>();
            for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
                String[] parts = pair.split("=", 2); args.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
            String body;
            if (exchange.getRequestURI().getPath().endsWith("efetch.fcgi")) {
                fetches.incrementAndGet();
                body = "<PubmedArticleSet>" + article("102") + article("101") + "</PubmedArticleSet>";
            } else {
                terms.add(args.get("term"));
                body = "{\"esearchresult\":{\"count\":\"2\",\"querytranslation\":\"fixture\",\"retstart\":\"0\",\"idlist\":"
                        + (args.containsKey("mindate") ? "[]" : "[\"101\",\"102\"]") + "}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            CollectionProperties properties = new CollectionProperties();
            properties.getEndpoints().put("pubmed", "http://127.0.0.1:" + server.getAddress().getPort());
            properties.setTimeout(Duration.ofSeconds(2));
            PubMedClient actual = new PubMedClient(new OfficialApiHttpClient(properties), properties);
            CollectionResult collected = new BiologyService(actual, source, 20, Duration.ofSeconds(10)).collect(identity);
            assertEquals("COLLECTED", collected.status()); assertEquals(26, terms.size());
            assertEquals(1, new HashSet<>(terms).size()); assertEquals(1, fetches.get());
            assertEquals(25, get(collected, "pubmed-annual").records().size());
            SourceResult details = get(collected, "pubmed");
            assertEquals(List.of("101", "102"), details.records().stream().map(row -> row.path("pmid").asText()).toList());
            assertTrue(details.records().get(0).path("rawXml").asText().contains("Fixture title"));
            assertEquals("10.1000/101", details.records().get(0).path("doi").asText());
            assertEquals(1, details.requests().size()); assertEquals(200, details.requests().get(0).httpStatus());
            assertEquals(25, get(collected, "pubmed-annual").requests().size()); verifyNoInteractions(pubmed);
        } finally { server.stop(0); httpThreads.shutdownNow(); assertTrue(httpThreads.awaitTermination(3, TimeUnit.SECONDS)); }
    }

    private BiologyService service() { return new BiologyService(pubmed, source, 20, Duration.ofSeconds(5)); }
    private void assertSourceThread() { assertTrue(Thread.currentThread().getName().startsWith("research-source-")); }
    private SourceResult get(CollectionResult result, String name) { return result.sources().stream().filter(item -> item.source().equals(name)).findFirst().orElseThrow(); }
    private SourceResult result(String name, boolean complete, SourceStatus status, long total, JsonNode... rows) {
        return new SourceResult(name, status, complete, total, List.of(rows), json.createObjectNode(), List.of(), List.of());
    }
    private SourceResult annual() { return result("pubmed-annual", true, SourceStatus.SUCCESS, 1, json.createObjectNode().put("year", 2025).put("count", 5)); }
    private SourceResult search(boolean complete, SourceStatus status, long total, String... ids) {
        return result("pubmed-search", complete, status, total, Arrays.stream(ids).map(id -> json.createObjectNode().put("pmid", id)).toArray(JsonNode[]::new));
    }
    private SourceResult details(List<String> ids) {
        return result("pubmed", true, SourceStatus.SUCCESS, ids.size(), ids.stream().map(id -> json.createObjectNode().put("pmid", id).put("rawXml", "<fixture/>"))
                .toArray(JsonNode[]::new));
    }
    private SourceResult block(CountDownLatch entered, CountDownLatch interrupted) throws InterruptedException {
        entered.countDown();
        try { new CountDownLatch(1).await(); throw new AssertionError("unreachable"); }
        catch (InterruptedException error) { interrupted.countDown(); throw error; }
    }
    private void awaitQueuedTask() {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (((ThreadPoolExecutor) source).getQueue().isEmpty() && System.nanoTime() < end) Thread.onSpinWait();
        assertFalse(((ThreadPoolExecutor) source).getQueue().isEmpty());
    }
    private String article(String id) {
        return "<PubmedArticle><MedlineCitation><PMID>" + id + "</PMID><Article><ArticleTitle>Fixture title</ArticleTitle>"
                + "<Abstract><AbstractText>Fixture abstract</AbstractText></Abstract></Article></MedlineCitation>"
                + "<PubmedData><ArticleIdList><ArticleId IdType=\"doi\">10.1000/" + id + "</ArticleId></ArticleIdList></PubmedData></PubmedArticle>";
    }
}
