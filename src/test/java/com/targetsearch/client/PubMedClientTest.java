package com.targetsearch.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PubMedClientTest {
    private final CollectionProperties config = new CollectionProperties();
    private final List<Map<String, String>> queries = new CopyOnWriteArrayList<>();
    private final List<String> accepts = new CopyOnWriteArrayList<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final AtomicInteger externalDtdHits = new AtomicInteger();
    private HttpServer server;
    private PubMedClient client;
    private String mode = "normal";

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/eutils", this::respond);
        server.createContext("/external", exchange -> { externalDtdHits.incrementAndGet(); send(exchange, 200, "private-external-data"); });
        server.start();
        config.getEndpoints().put("pubmed", "http://127.0.0.1:" + server.getAddress().getPort() + "/eutils/");
        config.setPageSize(2); config.setMaxPages(3); config.setTimeout(Duration.ofSeconds(2));
        config.setPubmedRetryDelay(Duration.ofMillis(10));
        client = new PubMedClient(new OfficialApiHttpClient(config), config,
                Clock.fixed(Instant.parse("2026-12-12T00:00:00Z"), ZoneId.of("Asia/Shanghai")));
    }

    @AfterEach void stop() { server.stop(0); workers.shutdownNow(); }

    @Test void collects25CompleteYearsUsingIdenticalEncodedQueryAndAuditedPdatFilters() {
        String term = "(MRGPRX2[Title/Abstract] OR \"Mrgpr X2\"[Title/Abstract]) AND humans[MeSH Terms]";
        SourceResult result = client.collectAnnualCounts(term);
        assertEquals("pubmed-annual", result.source());
        assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(result.complete()); assertEquals(25, result.total()); assertEquals(25, result.records().size());
        assertEquals(2001, result.records().get(0).path("year").asInt());
        assertEquals(2025, result.records().get(24).path("year").asInt());
        assertEquals(0, result.records().get(1).path("count").asLong());
        assertEquals("requestedYearRows", result.metadata().path("totalMeaning").asText());
        assertTrue(result.metadata().path("missingYears").isEmpty());
        assertEquals(25, queries.size());
        for (int i = 0; i < 25; i++) {
            Map<String, String> query = queries.get(i);
            assertEquals(term, query.get("term")); assertEquals("pubmed", query.get("db"));
            assertEquals("pdat", query.get("datetype")); assertEquals("0", query.get("retmax"));
            assertEquals((2001 + i) + "/01/01", query.get("mindate"));
            assertEquals((2001 + i) + "/12/31", query.get("maxdate"));
            assertEquals(i, result.records().get(i).path("requestIndex").asInt());
            assertTrue(result.records().get(i).path("periodComplete").asBoolean());
            assertTrue(result.records().get(i).path("rawResponse").has("esearchresult"));
        }
        assertAudit(result);
    }

    @Test void currentYearIsExplicitlyPartialAndCappedAtAsOfDate() {
        SourceResult result = client.collectAnnualCounts("MRGPRX2", 2026, 2026);
        assertTrue(result.complete());
        assertFalse(result.records().get(0).path("periodComplete").asBoolean());
        assertEquals("2026/12/12", queries.get(0).get("maxdate"));
    }

    @Test void annualFailurePreservesKnownRowsAndListsMissingYearsInsteadOfZeroFilling() {
        mode = "later-error";
        SourceResult result = client.collectAnnualCounts("MRGPRX2", 2023, 2025);
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete());
        assertEquals(3, result.total()); assertEquals(1, result.records().size());
        assertEquals("[2024,2025]", result.metadata().path("missingYears").toString());
        assertEquals(5, queries.size()); assertEquals(503, result.requests().get(1).httpStatus());
        assertEquals(3, result.metadata().path("retryCount").asInt());
        assertFalse(result.toString().contains("private-server-error"));
    }

    @Test void allZeroAnnualMeasurementsAreSuccessfulStatisticsRatherThanMissingData() {
        mode = "zero";
        SourceResult result = client.collectAnnualCounts("MRGPRX2", 2024, 2025);
        assertEquals(SourceStatus.SUCCESS, result.status()); assertTrue(result.complete());
        assertEquals(2, result.records().size());
        assertTrue(result.records().stream().allMatch(row -> row.path("count").asLong() == 0));
    }

    @Test void searchUsesRealCountAndReturnedOffsetsAndKeepsRawQueryTranslation() {
        SourceResult result = client.search("MRGPRX2 AND (mouse OR human)", 10);
        assertEquals("pubmed-search", result.source()); assertEquals(SourceStatus.SUCCESS, result.status());
        assertTrue(result.complete()); assertEquals(3, result.total());
        assertEquals(List.of("101", "102", "103"), result.records().stream().map(row -> row.path("pmid").asText()).toList());
        assertEquals("0", queries.get(0).get("retstart")); assertEquals("2", queries.get(1).get("retstart"));
        assertEquals("relevance", queries.get(0).get("sort"));
        assertEquals("translated query", result.metadata().path("pages").get(0).path("rawResponse").path("esearchresult").path("querytranslation").asText());
        assertEquals("https://pubmed.ncbi.nlm.nih.gov/103/", result.records().get(2).path("_links").path("self").path("href").asText());
        assertAudit(result);
    }

    @Test void searchCandidateLimitIsIncompleteWithoutChangingOfficialCount() {
        SourceResult result = client.search("MRGPRX2", 1);
        assertEquals(SourceStatus.SUCCESS, result.status()); assertFalse(result.complete());
        assertEquals(3, result.total()); assertEquals(1, result.records().size()); assertEquals(1, queries.size());
    }

    @Test void searchPageLimitIsIncompleteAndShortPagesDoNotSkipIds() {
        config.setMaxPages(1);
        assertFalse(client.search("MRGPRX2", 10).complete());
        queries.clear(); config.setMaxPages(3); mode = "short-pages";
        SourceResult result = client.search("MRGPRX2", 10);
        assertTrue(result.complete());
        assertEquals(List.of("0", "1", "2"), queries.stream().map(query -> query.get("retstart")).toList());
    }

    @Test void searchZeroHitsIsDistinctFromHttpFailure() {
        mode = "zero";
        SourceResult result = client.search("MRGPRX2", 10);
        assertEquals(SourceStatus.NO_HITS, result.status()); assertTrue(result.complete()); assertEquals(0, result.total());
    }

    @ParameterizedTest @ValueSource(strings = {"error-json", "invalid-count", "overflow-count", "missing-ids", "bad-id", "duplicate-id", "changed-total", "empty-page", "wrong-offset", "non-json"})
    void invalidSearchResultsAreFailuresNotFalseNoHits(String value) {
        mode = value;
        SourceResult result = client.search("MRGPRX2", 10);
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete());
        assertFalse(result.limitations().isEmpty());
        if (Set.of("duplicate-id", "changed-total", "wrong-offset").contains(mode)) assertEquals(2, result.records().size());
    }

    @Test void queryWarningsRemainVisibleWithRawResponseAndDoNotDisappearFromAnnualStatistics() {
        mode = "warning";
        SourceResult result = client.collectAnnualCounts("MRGPRX2", 2025, 2025);
        assertTrue(result.complete()); assertTrue(result.metadata().path("hasQueryWarnings").asBoolean());
        assertTrue(result.limitations().stream().anyMatch(text -> text.contains("检索警告")));
        assertTrue(result.records().get(0).path("rawResponse").path("esearchresult").has("warninglist"));
    }

    @Test void detailsRetrieveActualAbstractsMixedTitleTextDoiRawXmlAndCallerOrderInBatches() {
        SourceResult result = client.fetchDetails(List.of("103", "101", "103", "102"));
        assertEquals("pubmed", result.source()); assertTrue(result.complete()); assertEquals(3, result.total());
        assertEquals(List.of("103", "101", "102"), result.records().stream().map(row -> row.path("pmid").asText()).toList());
        assertEquals("103,101", queries.get(0).get("id")); assertEquals("102", queries.get(1).get("id"));
        var row = result.records().get(0);
        assertEquals("MRGPRX2 biology", row.path("title").asText());
        assertEquals("10.1000/103", row.path("doi").asText());
        assertEquals("RESULTS", row.path("abstract").get(0).path("label").asText());
        assertEquals("Real measured response.", row.path("abstract").get(0).path("text").asText());
        assertEquals("2025", row.path("publicationDate").path("Year").asText());
        assertTrue(row.path("rawXml").asText().contains("<AuthorList>"));
        assertEquals("application/xml", accepts.get(0)); assertAudit(result);
        String serialized = JsonMapper.builder().build().writeValueAsString(result);
        assertTrue(JsonMapper.builder().build().readTree(serialized).path("metadata").path("requestedPmids").isArray());
    }

    @Test void missingAbstractOrDoiDoesNotTurnExistingPublicationIntoNoHits() {
        mode = "no-abstract";
        SourceResult result = client.fetchDetails(List.of("101"));
        assertTrue(result.complete()); assertEquals(SourceStatus.SUCCESS, result.status());
        assertFalse(result.records().get(0).path("abstractAvailable").asBoolean());
        assertTrue(result.records().get(0).path("abstract").isEmpty());
        assertEquals("", result.records().get(0).path("doi").asText());
    }

    @Test void missingRequestedArticlePreservesReturnedDetailsAndIsIncomplete() {
        mode = "missing-detail";
        SourceResult result = client.fetchDetails(List.of("101", "102"));
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete());
        assertEquals(1, result.records().size()); assertEquals(2, result.total());
    }

    @Test void laterDetailBatchFailurePreservesEarlierRawRecordsAndAudit() {
        mode = "later-error";
        SourceResult result = client.fetchDetails(List.of("101", "102", "103"));
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals(2, result.records().size());
        assertEquals(5, result.requests().size()); assertEquals(503, result.requests().get(1).httpStatus());
    }

    @ParameterizedTest @ValueSource(strings = {"invalid-xml", "xml-error", "unknown-pmid", "duplicate-detail", "xxe", "empty-details", "xml-204"})
    void malformedOrUnrequestedDetailsCannotBecomeCompleteAndExternalEntitiesAreNotFetched(String value) {
        mode = value;
        SourceResult result = client.fetchDetails(List.of("101"));
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete());
        assertEquals(0, externalDtdHits.get());
        assertFalse(result.toString().contains("private-external-data"));
    }

    @Test void officialExternalDoctypeDoesNotTriggerDtdDownload() {
        mode = "doctype";
        assertTrue(client.fetchDetails(List.of("101")).complete());
        assertEquals(0, externalDtdHits.get());
    }

    @Test void supportsPubmedBookArticlesWithoutInventingMissingAbstracts() {
        mode = "book";
        SourceResult result = client.fetchDetails(List.of("101"));
        assertTrue(result.complete()); assertEquals("Book chapter", result.records().get(0).path("title").asText());
        assertEquals("Book title", result.records().get(0).path("journal").asText());
    }

    @Test void invalidInputsMakeNoRequests() {
        for (String query : Arrays.asList(null, "", "x\n", "a".repeat(1001))) assertEquals(SourceStatus.FAILED, client.search(query, 10).status());
        assertEquals(SourceStatus.FAILED, client.search("MRGPRX2", 1001).status());
        assertEquals(SourceStatus.FAILED, client.collectAnnualCounts("MRGPRX2", 2020, 2027).status());
        assertEquals(SourceStatus.FAILED, client.collectAnnualCounts("MRGPRX2", 1970, 2025).status());
        assertEquals(SourceStatus.FAILED, client.collectAnnualCounts("MRGPRX2", 2025, 2020).status());
        assertEquals(SourceStatus.FAILED, client.fetchDetails(Arrays.asList("101", null)).status());
        assertEquals(SourceStatus.FAILED, client.fetchDetails(List.of("101,102")).status());
        assertEquals(SourceStatus.FAILED, client.fetchDetails(List.of()).status());
        assertTrue(queries.isEmpty());
    }

    @Test void cancellationStopsBeforeAnyRequestAndBetweenPagesOrYears() {
        assertThrows(CancellationException.class, () -> client.search("MRGPRX2", 10, () -> true));
        assertThrows(CancellationException.class, () -> client.collectAnnualCounts("MRGPRX2", () -> true));
        assertThrows(CancellationException.class, () -> client.fetchDetails(List.of("101"), () -> true));
        assertTrue(queries.isEmpty());
        assertThrows(CancellationException.class, () -> client.collectAnnualCounts("MRGPRX2", 2024, 2025, () -> !queries.isEmpty()));
        assertEquals(1, queries.size());
    }

    @Test void timeoutRetriesThreeTimesAndKeepsEveryFinishedAudit() {
        mode = "slow"; config.setTimeout(Duration.ofMillis(100));
        SourceResult result = client.search("MRGPRX2", 10);
        assertEquals(SourceStatus.FAILED, result.status()); assertFalse(result.complete());
        assertEquals(4, result.requests().size()); assertNotNull(result.requests().get(0).retrievedAt());
        assertEquals(3, result.metadata().path("retryCount").asInt());
        assertEquals("RETRIES_EXHAUSTED", result.metadata().path("retryStopReason").asText());
    }

    @Test void retriesOnlyFailedYearUpToThreeTimesThenContinuesWithoutDuplicateYears() {
        mode = "retry-year";
        SourceResult result = client.collectAnnualCounts("MRGPRX2", 2023, 2025);
        assertTrue(result.complete(), result.limitations().toString()); assertEquals(3, result.records().size());
        assertEquals(List.of(2023, 2024, 2025), result.records().stream().map(row -> row.path("year").asInt()).toList());
        assertEquals(List.of(200,429,429,429,200,200), result.requests().stream().map(RequestAudit::httpStatus).toList());
        assertEquals(0, result.records().get(0).path("requestIndex").asInt());
        assertEquals(4, result.records().get(1).path("requestIndex").asInt());
        assertEquals(5, result.records().get(2).path("requestIndex").asInt());
        assertEquals(3, result.metadata().path("retryEvents").size()); assertTrue(result.metadata().path("missingYears").isEmpty());
        assertFalse(result.toString().contains("private-server-error"));
    }

    @Test void searchPageRetriesKeepEarlierCandidatesAndSuccessfulRequestIndices() {
        mode = "retry-search-page";
        SourceResult result = client.search("MRGPRX2", 10);
        assertTrue(result.complete()); assertEquals(List.of("101","102","103"), result.records().stream().map(row -> row.path("pmid").asText()).toList());
        assertEquals(List.of(200,503,503,200), result.requests().stream().map(RequestAudit::httpStatus).toList());
        assertEquals(3, result.records().get(2).path("requestIndex").asInt());
        assertEquals(2, result.metadata().path("pages").size());
    }

    @Test void detailBatchRetriesPreservePreviouslyFetchedXmlAndCallerOrderWithoutDuplicates() {
        mode = "retry-details";
        SourceResult result = client.fetchDetails(List.of("101","102","103"));
        assertTrue(result.complete(), result.limitations().toString()); assertEquals(5, result.requests().size());
        assertEquals(List.of("101","102","103"), result.records().stream().map(row -> row.path("pmid").asText()).toList());
        assertTrue(result.records().get(0).path("rawXml").asText().contains("101"));
        assertEquals(4, result.records().get(2).path("requestIndex").asInt());
    }

    @ParameterizedTest @ValueSource(ints = {400,401,403,404})
    void permanentHttpErrorsAreNotRetried(int status) {
        mode = "http-" + status;
        SourceResult result = client.search("MRGPRX2", 10);
        assertEquals(SourceStatus.FAILED, result.status()); assertEquals(1, queries.size());
        assertEquals(0, result.metadata().path("retryCount").asInt());
        assertEquals("NOT_RETRYABLE", result.metadata().path("retryStopReason").asText());
    }

    @Test void retryLimitIsThreeAfterTheInitialRequestAndCanBeDisabled() {
        mode = "http-429";
        SourceResult exhausted = client.collectAnnualCounts("MRGPRX2", 2025, 2025);
        assertEquals(4, queries.size()); assertEquals(3, exhausted.metadata().path("retryCount").asInt());
        assertEquals("RETRIES_EXHAUSTED", exhausted.metadata().path("retryStopReason").asText());
        assertEquals(0, exhausted.records().size()); assertEquals("[2025]", exhausted.metadata().path("missingYears").toString());
        queries.clear(); config.setPubmedMaxRetries(0);
        assertEquals(SourceStatus.FAILED, client.search("MRGPRX2", 10).status()); assertEquals(1, queries.size());
    }

    @Test void retryAfterIsRespectedAndExcessiveServerWaitStopsWithoutEarlyRetry() {
        mode = "retry-after";
        SourceResult recovered = client.collectAnnualCounts("MRGPRX2", 2025, 2025);
        assertTrue(recovered.complete()); assertEquals(2, queries.size());
        assertTrue(Duration.between(recovered.requests().get(0).retrievedAt(), recovered.requests().get(1).requestedAt()).toMillis() >= 950);
        mode = "long-retry-after"; queries.clear();
        SourceResult stopped = client.search("MRGPRX2", 10);
        assertEquals(1, queries.size()); assertEquals("RETRY_AFTER_TOO_LONG", stopped.metadata().path("retryStopReason").asText());
    }

    @Test void validationErrorsAreNotRetriedAndCancellationInterruptsRetryBackoff() throws Exception {
        mode = "non-json";
        assertEquals(SourceStatus.FAILED, client.search("MRGPRX2", 10).status()); assertEquals(1, queries.size());
        mode = "http-429"; queries.clear(); config.setPubmedRetryDelay(Duration.ofSeconds(2));
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> running = caller.submit(() -> client.search("MRGPRX2", 10, cancelled::get));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (queries.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
            assertFalse(queries.isEmpty()); cancelled.set(true);
            ExecutionException error = assertThrows(ExecutionException.class, () -> running.get(1, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, error.getCause()); assertEquals(1, queries.size());
        } finally { caller.shutdownNow(); assertTrue(caller.awaitTermination(2, TimeUnit.SECONDS)); }
    }

    @Test void sourceBudgetPreventsARetryThatWouldExceedTheRemainingTime() {
        OfficialApiHttpClient transport = mock(OfficialApiHttpClient.class);
        when(transport.get(any(), anyList(), any(), any())).thenAnswer(call -> {
            List<RequestAudit> audit = call.getArgument(1);
            audit.add(new RequestAudit("GET", call.getArgument(0).toString(), null, Instant.now().minusSeconds(115), Instant.now(), 429, ""));
            throw new OfficialApiHttpClient.ApiFailure("HTTP 429", true, Duration.ofSeconds(10));
        });
        PubMedClient limited = new PubMedClient(transport, config);
        SourceResult result = limited.search("MRGPRX2", 10);
        assertEquals("SOURCE_BUDGET_EXHAUSTED", result.metadata().path("retryStopReason").asText());
        assertEquals(0, result.metadata().path("retryCount").asInt());
        verify(transport, times(1)).get(any(), anyList(), any(), any());
    }

    @Test void retryConfigurationRejectsInvalidLimitsAndNcbiIntervals() {
        config.setPubmedMaxRetries(4);
        assertThrows(IllegalArgumentException.class, () -> new PubMedClient(new OfficialApiHttpClient(config), config));
        config.setPubmedMaxRetries(3); config.setPubmedRetryDelay(Duration.ZERO);
        assertThrows(IllegalArgumentException.class, () -> new PubMedClient(new OfficialApiHttpClient(config), config));
        config.setNcbiMinInterval(Duration.ofMillis(100));
        assertThrows(IllegalArgumentException.class, () -> new OfficialApiHttpClient(config));
    }

    private void assertAudit(SourceResult result) {
        for (RequestAudit audit : result.requests()) {
            assertEquals("GET", audit.method()); assertEquals(200, audit.httpStatus());
            assertNotNull(audit.requestedAt()); assertNotNull(audit.retrievedAt());
            assertTrue(audit.url().contains("db=pubmed"));
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        Map<String, String> query = new HashMap<>();
        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            String[] entry = pair.split("=", 2);
            query.put(entry[0], URLDecoder.decode(entry[1], StandardCharsets.UTF_8));
        }
        queries.add(query); accepts.add(exchange.getRequestHeaders().getFirst("Accept"));
        if (mode.startsWith("http-")) { send(exchange, Integer.parseInt(mode.substring(5)), "private-server-error"); return; }
        long sameYear = queries.stream().filter(q -> Objects.equals(q.get("mindate"), query.get("mindate"))).count();
        long samePage = queries.stream().filter(q -> Objects.equals(q.get("retstart"), query.get("retstart"))).count();
        long sameBatch = queries.stream().filter(q -> Objects.equals(q.get("id"), query.get("id"))).count();
        if (mode.equals("retry-year") && "2024/01/01".equals(query.get("mindate")) && sameYear <= 3
                || mode.equals("retry-search-page") && "2".equals(query.get("retstart")) && samePage <= 2
                || mode.equals("retry-details") && "103".equals(query.get("id")) && sameBatch <= 3) {
            send(exchange, mode.equals("retry-year") ? 429 : mode.equals("retry-details") ? 502 : 503, "private-server-error"); return;
        }
        if (mode.equals("retry-after") && queries.size() == 1 || mode.equals("long-retry-after")) {
            exchange.getResponseHeaders().set("Retry-After", mode.equals("long-retry-after") ? "3600" : "1");
            send(exchange, 429, "private-server-error"); return;
        }
        if (mode.equals("slow")) try { Thread.sleep(300); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        if (mode.equals("later-error") && queries.size() > 1) { send(exchange, 503, "private-server-error"); return; }
        if (exchange.getRequestURI().getPath().endsWith("efetch.fcgi")) { details(exchange, query); return; }
        if (mode.equals("non-json")) { send(exchange, 200, "<html>private-error</html>"); return; }
        var body = JsonMapper.builder().build().createObjectNode();
        var result = body.putObject("esearchresult").put("count", "3").put("querytranslation", "translated query");
        int start = Integer.parseInt(query.getOrDefault("retstart", "0"));
        result.put("retstart", String.valueOf(start));
        var ids = result.putArray("idlist");
        if (query.containsKey("mindate")) result.put("count", query.get("mindate").startsWith("2002") ? "0" : "5");
        else {
            int count = Math.min(Integer.parseInt(query.get("retmax")), mode.equals("short-pages") ? 1 : 2);
            for (int i = start; i < Math.min(3, start + count); i++) ids.add(String.valueOf(101 + i));
        }
        switch (mode) {
            case "zero" -> { result.put("count", "0"); ids.removeAll(); }
            case "error-json" -> body.put("error", "private-error");
            case "invalid-count" -> result.put("count", "wrong");
            case "overflow-count" -> result.put("count", "999999999999999999999999999");
            case "missing-ids" -> result.remove("idlist");
            case "bad-id" -> { ids.removeAll(); ids.add("bad"); }
            case "duplicate-id" -> { if (start > 0) { ids.removeAll(); ids.add("101"); } }
            case "changed-total" -> { if (start > 0) result.put("count", "4"); }
            case "empty-page" -> ids.removeAll();
            case "wrong-offset" -> { if (start > 0) result.put("retstart", "1"); }
            case "warning" -> result.putObject("warninglist").putArray("phrasesignored").add("a phrase");
        }
        send(exchange, 200, body.toString());
    }

    private void details(HttpExchange exchange, Map<String, String> query) throws IOException {
        StringBuilder xml = new StringBuilder();
        String external = "http://127.0.0.1:" + server.getAddress().getPort() + "/external";
        if (mode.equals("doctype")) xml.append("<!DOCTYPE PubmedArticleSet SYSTEM \"").append(external).append("\">");
        if (mode.equals("xxe")) xml.append("<!DOCTYPE PubmedArticleSet [<!ENTITY leak SYSTEM \"").append(external).append("\">]>");
        xml.append("<PubmedArticleSet>");
        List<String> ids = new ArrayList<>(Arrays.asList(query.get("id").split(",")));
        Collections.reverse(ids); // 官方返回顺序不应改变调用方的证据索引。
        if (mode.equals("missing-detail")) ids.remove(0);
        for (String id : ids) {
            if (mode.equals("unknown-pmid")) id = "999";
            String record = article(id);
            xml.append(record);
            if (mode.equals("duplicate-detail")) xml.append(record);
        }
        xml.append("</PubmedArticleSet>");
        String value = xml.toString();
        if (mode.equals("xml-error")) value = "<ERROR>private-error</ERROR>";
        if (mode.equals("invalid-xml")) value = "<PubmedArticleSet><broken>";
        if (mode.equals("empty-details")) value = "<PubmedArticleSet/>";
        if (mode.equals("xml-204")) { exchange.sendResponseHeaders(204, -1); exchange.close(); return; }
        send(exchange, 200, value);
    }

    private String article(String id) {
        if (mode.equals("book")) return "<PubmedBookArticle><BookDocument><PMID>" + id + "</PMID><ArticleTitle>Book chapter</ArticleTitle><Book><BookTitle>Book title</BookTitle><PubDate><Year>2025</Year></PubDate></Book></BookDocument></PubmedBookArticle>";
        String abstractText = mode.equals("xxe") ? "&leak;" : "Real <i>measured</i> response.";
        String abstractXml = mode.equals("no-abstract") ? "" : "<Abstract><AbstractText Label=\"RESULTS\" NlmCategory=\"RESULTS\">" + abstractText + "</AbstractText></Abstract>";
        String doi = mode.equals("no-abstract") ? "" : "<ArticleId IdType=\"doi\">10.1000/" + id + "</ArticleId>";
        return "<PubmedArticle><MedlineCitation><PMID>" + id + "</PMID><Article><ArticleTitle>MRGPRX2 <i>biology</i></ArticleTitle><Journal><Title>Test journal</Title><JournalIssue><PubDate><Year>2025</Year><Month>Dec</Month></PubDate></JournalIssue></Journal>"
                + abstractXml + "<AuthorList><Author><LastName>Smith</LastName></Author></AuthorList></Article></MedlineCitation><PubmedData><ArticleIdList>" + doi + "</ArticleIdList></PubmedData></PubmedArticle>";
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
