package com.targetsearch.tools;

import com.targetsearch.client.PdbeClient;
import com.targetsearch.client.RcsbClient;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StructureToolExecutorTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final RcsbClient rcsb = mock(RcsbClient.class);
    private final PdbeClient pdbe = mock(PdbeClient.class);
    private final ExecutorService source = new CollectionConfiguration().collectionExecutor(1, 1);
    private final Identity identity = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606,
            "Homo sapiens", true, List.of());
    private StructureToolExecutor tools;
    private final Logger logger = (Logger) LoggerFactory.getLogger(StructureToolExecutor.class);
    private final ListAppender<ILoggingEvent> output = new ListAppender<>() {
        @Override protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            synchronized (list) { super.append(event); }
        }
    };

    @BeforeEach void setup() throws Exception {
        output.setContext(logger.getLoggerContext()); output.start(); logger.addAppender(output);
        tools = new StructureToolExecutor(rcsb, pdbe,
                new StructureToolCatalog(new ClassPathResource("tools/structure-tools.json")), source, 2, Duration.ofMillis(250));
    }
    @AfterEach void stop() throws Exception {
        try { source.shutdownNow(); assertTrue(source.awaitTermination(3, TimeUnit.SECONDS)); }
        finally { logger.detachAppender(output); output.stop(); }
    }

    @Test void executesInSourcePoolAndAddsNewSearchHitsToThisSessionsCandidates() {
        AtomicReference<String> thread = new AtomicReference<>();
        when(rcsb.collect(eq("Q96LB1"), any())).thenAnswer(call -> { thread.set(Thread.currentThread().getName()); return search(); });
        when(pdbe.collect(eq("7VV6"), any())).thenReturn(new SourceResult("pdbe", SourceStatus.SUCCESS, true, 1,
                List.of(json.createObjectNode().put("pdbId", "7vv6")), json.createObjectNode(), List.of(), List.of()));
        var session = tools.open("task", identity, List.of(), () -> false);
        JsonNode found = json.readTree(session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}"));
        assertEquals("SUCCESS", found.path("status").asText());
        JsonNode details = json.readTree(session.callbacks()[1].call("{\"pdbId\":\"7VV6\"}"));
        assertEquals("SUCCESS", details.path("status").asText());
        assertTrue(thread.get().startsWith("research-source-"));
        assertEquals(2, session.evidence().get(0).records().size());
        assertTrue(session.references(Set.of("rcsb:status")).containsAll(Set.of("structure-tools:1", "structure-tools:2", "rcsb:status")));
        assertEquals(new StructureToolExecutor.CallSummary(2, 2, 0), session.summary());
        assertLogPairs(2);
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具客户端开始 ")
                && message.contains("thread=research-source-")));
    }

    @Test void completeSearchIsReusedAndCallsAreBounded() {
        var session = tools.open("cached", identity, List.of(search()), () -> false);
        String args = "{\"uniprotAccession\":\"Q96LB1\"}";
        assertTrue(json.readTree(session.callbacks()[0].call(args)).path("cached").asBoolean());
        session.callbacks()[0].call(args);
        assertThrows(StructureToolExecutor.ToolBudgetExceeded.class, () -> session.callbacks()[0].call(args));
        assertEquals(2, session.evidence().get(0).records().size());
        assertEquals(new StructureToolExecutor.CallSummary(3, 2, 2), session.summary());
        assertLogPairs(3);
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ")
                && message.contains("call=1 ") && message.contains("status=SUCCESS") && message.contains("cached=true")));
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ")
                && message.contains("call=3 ") && message.contains("status=REJECTED") && message.contains("reason=CALL_LIMIT")));
        assertFalse(messages().stream().anyMatch(message -> message.startsWith("结构工具客户端开始 ")));
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void rejectsExtraArgumentsAndWrongTargetWithoutCallingClients() {
        var session = tools.open("invalid", identity, List.of(search()), () -> false);
        JsonNode extra = json.readTree(session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\",\"endpoint\":\"http://unexpected/private-secret\"}"));
        assertEquals("FAILED", extra.path("status").asText());
        assertTrue(extra.path("arguments").isEmpty());
        JsonNode other = json.readTree(session.callbacks()[0].call("{\"uniprotAccession\":\"P69905\"}"));
        assertEquals("FAILED", other.path("status").asText());
        assertLogPairs(2);
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ") && message.contains("reason=INVALID_ARGUMENT")));
        assertFalse(messages().stream().anyMatch(message -> message.contains("private-secret") || message.contains("http://unexpected")));
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void candidatesAndCitationIdsDoNotLeakBetweenTasks() {
        var one = tools.open("one", identity, List.of(search()), () -> false);
        var two = tools.open("two", identity, List.of(), () -> false);
        one.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}");
        JsonNode denied = json.readTree(two.callbacks()[1].call("{\"pdbId\":\"7VV6\"}"));
        assertEquals("FAILED", denied.path("status").asText());
        assertEquals("structure-tools:1", denied.path("evidenceId").asText());
        assertEquals(1, one.evidence().get(0).records().size());
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void oversizedResultIsRetainedButNotSentAsModelEvidence() {
        SourceResult large = new SourceResult("rcsb", SourceStatus.SUCCESS, true, 1,
                List.of(json.createObjectNode().put("identifier", "7VV6").put("large", "X".repeat(30000))),
                json.createObjectNode(), List.of(), List.of());
        var session = tools.open("large", identity, List.of(large), () -> false);
        JsonNode response = json.readTree(session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}"));
        assertTrue(response.path("modelInputLimited").asBoolean());
        assertFalse(response.has("result"));
        assertEquals(30000, session.evidence().get(0).records().get(0).path("result").path("records").get(0).path("large").asText().length());
        assertTrue(session.coverage().get(0).limited());
    }

    @Test void timeoutInterruptsTheActualSourceFutureAndRetainsFailure() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        when(rcsb.collect(anyString(), any())).thenAnswer(call -> {
            try { new CountDownLatch(1).await(); return search(); }
            catch (InterruptedException error) { interrupted.countDown(); throw new CancellationException(); }
        });
        var session = tools.open("timeout", identity, List.of(), () -> false);
        JsonNode result = json.readTree(session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}"));
        assertEquals("FAILED", result.path("status").asText());
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        assertFalse(session.evidence().get(0).complete());
        assertLogPairs(1);
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ") && message.contains("reason=TIMEOUT")));
    }

    @Test void fullSourcePoolReturnsFailureInsteadOfRunningOnCaller() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        source.submit(() -> { entered.countDown(); release.await(); return null; });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        source.submit(() -> null);
        try {
            var session = tools.open("busy", identity, List.of(), () -> false);
            assertEquals("FAILED", json.readTree(session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}")).path("status").asText());
            assertLogPairs(1);
            assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ") && message.contains("reason=EXECUTOR_REJECTED")));
            verifyNoInteractions(rcsb, pdbe);
        } finally { release.countDown(); }
    }

    @Test void cancellationPreventsEvenCachedToolExecution() {
        var session = tools.open("cancelled", identity, List.of(search()), () -> true);
        assertThrows(CancellationException.class, () -> session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}"));
        assertTrue(session.evidence().isEmpty());
        assertEquals(new StructureToolExecutor.CallSummary(1, 0, 0), session.summary());
        assertLogPairs(1);
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ") && message.contains("status=CANCELLED")));
        verifyNoInteractions(rcsb, pdbe);
    }

    @Test void oldAnalysisJsonDeserializesWithEmptyToolEvidence() {
        Analysis analysis = json.readValue("{\"status\":\"COMPLETED\",\"answer\":\"正文\",\"elapsedMs\":1,\"message\":\"旧记录\",\"inputCoverage\":[],\"sections\":[],\"interpretationGuide\":null}", Analysis.class);
        assertTrue(analysis.toolSources().isEmpty());
    }

    @Test void clientExceptionHasBothEndLogsWithoutLeakingExceptionBody() {
        when(rcsb.collect(anyString(), any())).thenThrow(new IllegalStateException("private-client-response"));
        var session = tools.open("client-error", identity, List.of(), () -> false);
        session.callbacks()[0].call("{\"uniprotAccession\":\"Q96LB1\"}");
        assertLogPairs(1);
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具客户端结束 ")
                && message.contains("status=FAILED") && message.contains("errorType=IllegalStateException")));
        assertTrue(messages().stream().anyMatch(message -> message.startsWith("结构工具结束 ") && message.contains("reason=EXECUTION_FAILED")));
        assertFalse(messages().stream().anyMatch(message -> message.contains("private-client-response")));
    }

    private List<String> messages() {
        synchronized (output.list) { return output.list.stream().map(ILoggingEvent::getFormattedMessage).toList(); }
    }

    private void assertLogPairs(int count) {
        List<String> messages = messages();
        assertEquals(count, messages.stream().filter(message -> message.startsWith("结构工具开始 ")).count());
        assertEquals(count, messages.stream().filter(message -> message.startsWith("结构工具结束 ")).count());
        for (int call = 1; call <= count; call++) {
            String marker = "call=" + call + " ";
            assertTrue(messages.stream().anyMatch(message -> message.startsWith("结构工具结束 ")
                    && message.contains(marker) && message.contains("elapsedMs=")));
        }
    }

    private SourceResult search() {
        return new SourceResult("rcsb", SourceStatus.SUCCESS, true, 1,
                List.of(json.createObjectNode().put("identifier", "7VV6")), json.createObjectNode(), List.of(), List.of());
    }
}
