package com.targetsearch.service;

import com.sun.net.httpserver.HttpServer;
import com.targetsearch.client.OfficialApiHttpClient;
import com.targetsearch.client.PdbeClient;
import com.targetsearch.client.RcsbClient;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.Duration;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StructureServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final RcsbClient rcsb = mock(RcsbClient.class);
    private final PdbeClient pdbe = mock(PdbeClient.class);
    private final CollectionProperties properties = new CollectionProperties();
    private final ExecutorService workflow = Executors.newSingleThreadExecutor();
    private ExecutorService source = new CollectionConfiguration().collectionExecutor(4, 4);
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17949", "ENSG00000183695", "Q96LB1",
            9606, "Homo sapiens", true, List.of());

    @AfterEach void stop() throws Exception {
        workflow.shutdownNow();
        source.shutdownNow();
        assertTrue(workflow.awaitTermination(3, TimeUnit.SECONDS));
        assertTrue(source.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test void preservesIdentityRawDetailsAndDeterministicAuditIndicesDespiteReverseCompletion() throws Exception {
        when(rcsb.collect(eq("Q96LB1"), any())).thenReturn(search(true, SourceStatus.SUCCESS, 2, "7VV6", "1UBQ"));
        CountDownLatch secondDone = new CountDownLatch(1);
        SourceResult first = detail("7vv6", SourceStatus.SUCCESS, true);
        SourceResult second = detail("1ubq", SourceStatus.SUCCESS, true);
        when(pdbe.collect(eq("7VV6"), any())).thenAnswer(call -> { assertTrue(secondDone.await(2, TimeUnit.SECONDS)); return first; });
        when(pdbe.collect(eq("1UBQ"), any())).thenAnswer(call -> { secondDone.countDown(); return second; });
        SourceResult hgnc = new SourceResult("hgnc", SourceStatus.SUCCESS, true, 1,
                List.of(json.createObjectNode().put("symbol", "MRGPRX2")), json.createObjectNode(), List.of(), List.of());
        var resolved = new TargetIdentityResolver.Resolved(identity, List.of(hgnc), "");
        CollectionResult result = workflow.submit(() -> service().collectAfterIdentity("MRGPRX2", "task-1", resolved, () -> false))
                .get(3, TimeUnit.SECONDS);
        assertEquals("task-1", result.requestId());
        assertEquals(identity, result.identity());
        assertSame(hgnc, result.sources().get(0));
        assertEquals("COLLECTED", result.status());
        assertNull(result.analysis());
        SourceResult merged = source(result, "pdbe");
        assertTrue(merged.complete());
        assertEquals(2, merged.total());
        assertEquals(List.of(first.records().get(0), second.records().get(0)), merged.records());
        assertEquals(List.of(first.requests().get(0), second.requests().get(0)), merged.requests());
        var entries = merged.metadata().path("entries");
        assertEquals("7VV6", entries.get(0).path("rcsbIdentifier").asText());
        assertEquals(2, entries.get(1).path("recordStartIndex").asInt());
        assertEquals(2, entries.get(1).path("requestStartIndex").asInt());
        assertEquals(2, entries.get(1).path("metadata").path("datasets").path("summary").path("requestIndex").asInt());
        assertEquals(1, second.metadata().path("datasets").path("summary").path("requestIndex").asInt(), "不修改客户端原始metadata");
    }

    @Test void boundsInFlightEntriesAndRunsAllHttpWorkInSourcePool() throws Exception {
        properties.setStructureParallelism(2);
        AtomicReference<String> searchThread = new AtomicReference<>();
        when(rcsb.collect(anyString(), any())).thenAnswer(call -> {
            searchThread.set(Thread.currentThread().getName());
            return search(true, SourceStatus.SUCCESS, 6, "1AAA", "1AAB", "1AAC", "1AAD", "1AAE", "1AAF");
        });
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger(), calls = new AtomicInteger();
        when(pdbe.collect(anyString(), any())).thenAnswer(call -> {
            assertTrue(Thread.currentThread().getName().startsWith("research-source-"));
            calls.incrementAndGet();
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            entered.countDown();
            try { assertTrue(release.await(2, TimeUnit.SECONDS)); return detail(call.getArgument(0), SourceStatus.SUCCESS, true); }
            finally { active.decrementAndGet(); }
        });
        Future<CollectionResult> result = workflow.submit(() -> service().collect(identity));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
            assertEquals(0, ((ThreadPoolExecutor) source).getQueue().size());
        } finally { release.countDown(); }
        assertEquals("COLLECTED", result.get(3, TimeUnit.SECONDS).status());
        assertEquals(6, calls.get());
        assertTrue(peak.get() <= 2);
        assertTrue(searchThread.get().startsWith("research-source-"));
    }

    @Test void integratesRealClientsThroughLocalHttpAndRebasesAllFourDatasetAudits() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpThreads = Executors.newFixedThreadPool(2);
        AtomicInteger calls = new AtomicInteger();
        server.setExecutor(httpThreads);
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            JsonNode response;
            if (path.equals("/rcsb")) {
                JsonNode query = json.readTree(exchange.getRequestBody());
                boolean valid = "POST".equals(exchange.getRequestMethod())
                        && "Q96LB1".equals(query.path("query").path("nodes").get(0).path("parameters").path("value").asText());
                if (!valid) { exchange.sendResponseHeaders(400, -1); exchange.close(); return; }
                var result = json.createObjectNode().put("result_type", "entry").put("total_count", 2);
                result.putArray("result_set").addObject().put("identifier", "7VV6");
                result.withArray("result_set").addObject().put("identifier", "1UBQ");
                response = result;
            } else {
                String[] segments = path.split("/");
                String part = segments[2], id = segments[3];
                var root = json.createObjectNode();
                var rows = root.putArray(id);
                switch (part) {
                    case "summary" -> rows.addObject().put("title", "Raw " + id)
                            .putArray("experimental_method").add("X-ray diffraction");
                    case "experiment" -> rows.addObject().put("resolution", 3.3).put("raw_extra", "retained");
                    case "publications" -> rows.addObject().put("doi", "fixture-doi-" + id);
                    case "ligand_monomers" -> { /* 明确空数组，可选详情无数据。 */ }
                    default -> { exchange.sendResponseHeaders(404, -1); exchange.close(); return; }
                }
                response = root;
            }
            byte[] body = json.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            properties.getEndpoints().put("rcsb", base + "/rcsb");
            properties.getEndpoints().put("pdbe", base + "/pdbe");
            properties.setTimeout(Duration.ofSeconds(2));
            OfficialApiHttpClient http = new OfficialApiHttpClient(properties);
            StructureService service = new StructureService(new RcsbClient(http, properties), new PdbeClient(http, properties), source, properties);
            CollectionResult result = workflow.submit(() -> service.collect(identity)).get(5, TimeUnit.SECONDS);
            assertEquals("COLLECTED", result.status());
            assertEquals(9, calls.get());
            SourceResult merged = source(result, "pdbe");
            assertEquals(8, merged.requests().size());
            assertEquals("7vv6", merged.records().get(0).path("pdbId").asText());
            assertEquals("retained", merged.records().get(1).path("experiment").get(0).path("raw_extra").asText());
            assertEquals(8, merged.metadata().path("entries").get(1).path("metadata").path("datasets")
                    .path("publications").path("requestIndex").asInt());
            assertTrue(merged.requests().get(7).url().endsWith("/publications/1ubq"));
            assertEquals("NO_HITS", merged.metadata().path("entries").get(1).path("metadata").path("datasets")
                    .path("ligand_monomers").path("status").asText());
            assertNull(result.analysis());
            verifyNoInteractions(rcsb, pdbe);
        } finally {
            server.stop(0);
            httpThreads.shutdownNow();
            assertTrue(httpThreads.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test void worksWithOneSourceWorkerAndSmallQueueWithoutNestedPoolWaiting() throws Exception {
        source.shutdownNow();
        source = new CollectionConfiguration().collectionExecutor(1, 1);
        properties.setStructureParallelism(1);
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 3, "1AAA", "1AAB", "1AAC"));
        when(pdbe.collect(anyString(), any())).thenAnswer(call -> detail(call.getArgument(0), SourceStatus.SUCCESS, true));
        CollectionResult result = workflow.submit(() -> service().collect(identity)).get(3, TimeUnit.SECONDS);
        assertEquals("COLLECTED", result.status());
        assertEquals(3, source(result, "pdbe").records().size());
    }

    @Test void completeEmptySearchDoesNotQueryPdbeOrInventPdbeNoHits() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.NO_HITS, 0));
        CollectionResult result = service().collect(identity);
        assertEquals("COLLECTED", result.status());
        assertEquals(List.of("rcsb"), result.sources().stream().map(SourceResult::source).toList());
        verifyNoInteractions(pdbe);
    }

    @Test void failedEmptySearchRemainsPartialAndDoesNotQueryPdbe() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(false, SourceStatus.FAILED, -1));
        CollectionResult result = service().collect(identity);
        assertEquals("PARTIAL", result.status());
        assertFalse(source(result, "rcsb").complete());
        verifyNoInteractions(pdbe);
    }

    @Test void truncatedSearchCollectsKnownEntriesButNeverClaimsCompleteCoverage() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(false, SourceStatus.SUCCESS, 10, "7VV6"));
        when(pdbe.collect(anyString(), any())).thenReturn(detail("7vv6", SourceStatus.SUCCESS, true));
        CollectionResult result = service().collect(identity);
        assertEquals("PARTIAL", result.status());
        SourceResult merged = source(result, "pdbe");
        assertEquals(10, merged.total());
        assertEquals(1, merged.records().size());
        assertFalse(merged.complete());
        assertFalse(merged.metadata().path("searchComplete").asBoolean());
    }

    @Test void failedSearchStillRetainsAndEnrichesEarlierPages() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(false, SourceStatus.FAILED, 3, "7VV6"));
        when(pdbe.collect(anyString(), any())).thenReturn(detail("7vv6", SourceStatus.SUCCESS, true));
        CollectionResult result = service().collect(identity);
        assertEquals("PARTIAL", result.status());
        assertEquals(1, source(result, "pdbe").records().size());
        assertEquals("FAILED", source(result, "pdbe").metadata().path("searchStatus").asText());
    }

    @Test void failedDetailKeepsPartialRawDataAndDoesNotPreventOtherEntries() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 2, "7VV6", "1UBQ"));
        when(pdbe.collect(eq("7VV6"), any())).thenReturn(detail("7vv6", SourceStatus.FAILED, false));
        when(pdbe.collect(eq("1UBQ"), any())).thenReturn(detail("1ubq", SourceStatus.SUCCESS, true));
        CollectionResult result = service().collect(identity);
        SourceResult merged = source(result, "pdbe");
        assertEquals("PARTIAL", result.status());
        assertEquals(2, merged.records().size());
        assertEquals(2, merged.requests().size());
        assertEquals(SourceStatus.FAILED, merged.status());
        assertEquals("SUCCESS", merged.metadata().path("entries").get(1).path("status").asText());
        verify(pdbe, times(2)).collect(anyString(), any());
    }

    @Test void missingPdbeSummaryForKnownRcsbEntryIsAGapRatherThanAbsenceOfStructure() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 1, "7VV6"));
        when(pdbe.collect(anyString(), any())).thenReturn(new SourceResult("pdbe", SourceStatus.NO_HITS, true, 0,
                List.of(), json.createObjectNode(), List.of(), List.of("摘要无返回")));
        SourceResult merged = source(service().collect(identity), "pdbe");
        assertEquals(SourceStatus.FAILED, merged.status());
        assertFalse(merged.complete());
        assertEquals(1, merged.total());
        assertEquals("NO_HITS", merged.metadata().path("entries").get(0).path("status").asText());
        assertTrue(merged.limitations().stream().anyMatch(s -> s.contains("采集缺口")));
    }

    @Test void unexpectedClientExceptionIsIsolatedAndSanitizedWithoutRetry() {
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 2, "7VV6", "1UBQ"));
        when(pdbe.collect(eq("7VV6"), any())).thenThrow(new IllegalStateException("secret"));
        when(pdbe.collect(eq("1UBQ"), any())).thenReturn(detail("1ubq", SourceStatus.SUCCESS, true));
        SourceResult merged = source(service().collect(identity), "pdbe");
        assertEquals(1, merged.records().size());
        assertEquals("FAILED", merged.metadata().path("entries").get(0).path("status").asText());
        assertFalse(merged.toString().contains("secret"));
        verify(pdbe).collect(eq("7VV6"), any());
    }

    @Test void unexpectedSearchExceptionBecomesFailedSource() {
        when(rcsb.collect(anyString(), any())).thenThrow(new IllegalStateException("secret"));
        CollectionResult result = service().collect(identity);
        assertEquals("PARTIAL", result.status());
        assertEquals(SourceStatus.FAILED, source(result, "rcsb").status());
        assertFalse(result.toString().contains("secret"));
        verifyNoInteractions(pdbe);
    }

    @Test void unresolvedIdentityPreservesDiagnosticsAndStopsBeforeSourceSubmission() {
        SourceResult hgnc = search(false, SourceStatus.FAILED, -1);
        CollectionResult result = service().collectAfterIdentity("unknown", "task-x",
                new TargetIdentityResolver.Resolved(null, List.of(hgnc), "身份不明确"), () -> false);
        assertEquals("IDENTITY_UNRESOLVED", result.status());
        assertNull(result.identity());
        assertEquals(List.of(hgnc), result.sources());
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void rejectsUnverifiedIdentityAndInvalidParallelismBeforeQueries() {
        Identity mouse = new Identity("Mrgprx2", "", "", "Q96LB1", 10090, "Mus musculus", true, List.of());
        assertThrows(IllegalArgumentException.class, () -> service().collect(mouse));
        properties.setStructureParallelism(0);
        assertThrows(IllegalArgumentException.class, () -> service().collect(identity));
        properties.setStructureParallelism(33);
        assertThrows(IllegalArgumentException.class, () -> service().collect(identity));
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void fullPoolRejectsSearchWithoutExecutingHttpOnCallerThread() throws Exception {
        source.shutdownNow();
        source = new CollectionConfiguration().collectionExecutor(1, 1);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        source.submit(() -> { started.countDown(); release.await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        source.submit(() -> null);
        try {
            CollectionResult result = service().collect(identity);
            assertEquals("PARTIAL", result.status());
            assertTrue(source(result, "rcsb").limitations().get(0).contains("线程池"));
            verifyNoInteractions(rcsb, pdbe);
        } finally { release.countDown(); }
    }

    @Test void rejectedDetailIsRecordedWithoutRetryAndLaterEntriesStillRun() {
        source.shutdownNow();
        AtomicInteger submissions = new AtomicInteger();
        source = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4)) {
            @Override public void execute(Runnable work) {
                if (submissions.incrementAndGet() == 2) throw new RejectedExecutionException("test rejection");
                super.execute(work);
            }
        };
        properties.setStructureParallelism(1);
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 2, "7VV6", "1UBQ"));
        when(pdbe.collect(eq("1UBQ"), any())).thenReturn(detail("1ubq", SourceStatus.SUCCESS, true));
        SourceResult merged = source(service().collect(identity), "pdbe");
        assertEquals(SourceStatus.FAILED, merged.status());
        assertEquals(1, merged.records().size());
        verify(pdbe, never()).collect(eq("7VV6"), any());
        verify(pdbe).collect(eq("1UBQ"), any());
    }

    @Test void cancellationBeforeStartDoesNotTouchSources() {
        assertThrows(CancellationException.class, () -> service().collect(identity, "cancelled", () -> true));
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void cancellationDuringDetailsInterruptsInFlightAndStopsFurtherSubmission() throws Exception {
        properties.setStructureParallelism(1);
        when(rcsb.collect(anyString(), any())).thenReturn(search(true, SourceStatus.SUCCESS, 2, "7VV6", "1UBQ"));
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        when(pdbe.collect(eq("7VV6"), any())).thenAnswer(call -> {
            entered.countDown();
            try { new CountDownLatch(1).await(); return detail("7vv6", SourceStatus.SUCCESS, true); }
            catch (InterruptedException error) { interrupted.countDown(); throw new CancellationException(); }
        });
        AtomicBoolean cancelled = new AtomicBoolean();
        Future<CollectionResult> result = workflow.submit(() -> service().collect(identity, "cancel-me", cancelled::get));
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        cancelled.set(true);
        ExecutionException error = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause());
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        verify(pdbe, never()).collect(eq("1UBQ"), any());
    }

    @Test void clientCancellationPropagatesRatherThanReturningNormalPartialResult() {
        when(rcsb.collect(anyString(), any())).thenThrow(new CancellationException("cancel"));
        assertThrows(CancellationException.class, () -> service().collect(identity));
        verifyNoInteractions(pdbe);
    }

    @Test void queuedSearchDoesNotHangWhenShutdownNowRemovesItsFuture() throws Exception {
        source.shutdownNow();
        source = new CollectionConfiguration().collectionExecutor(1, 1);
        CountDownLatch started = new CountDownLatch(1);
        source.submit(() -> { started.countDown(); new CountDownLatch(1).await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        CountDownLatch submitted = new CountDownLatch(1);
        // 轮询队列只用于测试，确保shutdownNow移除的是已经排队的RCSB任务。
        Future<CollectionResult> result = workflow.submit(() -> { submitted.countDown(); return service().collect(identity); });
        assertTrue(submitted.await(2, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (((ThreadPoolExecutor) source).getQueue().isEmpty() && System.nanoTime() < deadline) Thread.onSpinWait();
        assertFalse(((ThreadPoolExecutor) source).getQueue().isEmpty());
        source.shutdownNow();
        assertEquals("PARTIAL", result.get(3, TimeUnit.SECONDS).status());
        verifyNoInteractions(rcsb, pdbe);
    }

    private StructureService service() { return new StructureService(rcsb, pdbe, source, properties); }

    private SourceResult source(CollectionResult result, String name) {
        return result.sources().stream().filter(s -> s.source().equals(name)).findFirst().orElseThrow();
    }

    private SourceResult search(boolean complete, SourceStatus status, long total, String... ids) {
        List<JsonNode> records = Arrays.stream(ids).<JsonNode>map(id -> json.createObjectNode().put("identifier", id).put("score", 1.0)).toList();
        return new SourceResult("rcsb", status, complete, total, records, json.createObjectNode(), List.of(), List.of());
    }

    private SourceResult detail(String id, SourceStatus status, boolean complete) {
        var record = json.createObjectNode().put("pdbId", id);
        record.putArray("summary").addObject().put("title", "Raw title " + id);
        var metadata = json.createObjectNode().put("pdbId", id);
        metadata.putObject("datasets").putObject("summary").put("status", "SUCCESS").put("requestIndex", 1);
        RequestAudit audit = new RequestAudit("GET", "http://fixture/summary/" + id, null, Instant.now(), Instant.now(), 200, "");
        return new SourceResult("pdbe", status, complete, 1, List.of(record), metadata, List.of(audit),
                status == SourceStatus.SUCCESS ? List.of() : List.of("实验详情请求失败"));
    }
}
