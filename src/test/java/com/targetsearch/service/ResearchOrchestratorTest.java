package com.targetsearch.service;

import com.targetsearch.agents.StructureAgent;
import com.targetsearch.agents.BiologyAgent;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.task.*;
import com.targetsearch.task.TaskRepository.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResearchOrchestratorTest {
    private final ConcurrentMap<String, StoredTask> stored = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CollectionResult> results = new ConcurrentHashMap<>();
    private final TaskRepository repository = new TaskRepository() {
        public boolean create(ResearchTask task) { return stored.putIfAbsent(task.taskId(), new StoredTask(task, 1)) == null; }
        public Optional<StoredTask> findById(String id) { return Optional.ofNullable(stored.get(id)); }
        public Optional<CollectionResult> findResultById(String id) { return Optional.ofNullable(results.get(id)); }
        public UpdateResult compareAndSet(ResearchTask task, long version, CollectionResult result) {
            StoredTask current = stored.get(task.taskId());
            if (current == null) return UpdateResult.NOT_FOUND;
            if (current.version() != version || !stored.replace(task.taskId(), current, new StoredTask(task, version + 1))) return UpdateResult.VERSION_CONFLICT;
            if (result != null) results.put(task.taskId(), result);
            return UpdateResult.UPDATED;
        }
    };
    private final JsonMapper json = JsonMapper.builder().build();
    private final TaskService tasks = new TaskService(repository);
    private final IdentityCollectionService identity = mock(IdentityCollectionService.class);
    private final StructureService structure = mock(StructureService.class);
    private final StructureAgent agent = mock(StructureAgent.class);
    private final BiologyService biology = mock(BiologyService.class);
    private final BiologyAgent biologyAgent = mock(BiologyAgent.class);
    private final CollectionConfiguration configuration = new CollectionConfiguration();
    private ExecutorService workflow = configuration.workflowExecutor(2, 16);
    private final ExecutorService source = configuration.collectionExecutor(1, 2), llm = configuration.llmExecutor(1, 2);
    private ResearchOrchestrator orchestrator;
    private final Identity verified = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606,
            "Homo sapiens", true, List.of());
    private TargetIdentityResolver.Resolved resolved;

    @BeforeEach void setup() {
        resolved = new TargetIdentityResolver.Resolved(verified, List.of(source("hgnc"), source("uniprot")), "");
        when(identity.resolveIdentity(anyString(), any())).thenReturn(resolved);
        when(identity.collectAfterIdentity(anyString(), anyString(), same(resolved), any())).thenAnswer(call -> first(call.getArgument(1), true));
        when(structure.collectAfterIdentity(anyString(), anyString(), same(resolved), any())).thenAnswer(call -> third(call.getArgument(1)));
        when(agent.analyze(any(CollectionResult.class), any())).thenReturn(analysis("structure", true));
        when(biology.collectAfterIdentity(anyString(), anyString(), same(resolved), any())).thenAnswer(call -> second(call.getArgument(1)));
        when(biologyAgent.analyze(any(CollectionResult.class), any())).thenReturn(analysis("biology", true));
        orchestrator = new ResearchOrchestrator(tasks, identity, structure, agent, biology, biologyAgent, workflow);
    }

    @AfterEach void stop() throws Exception {
        orchestrator.shutdown(); workflow.shutdownNow(); source.shutdownNow(); llm.shutdownNow();
        assertTrue(workflow.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(source.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(llm.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test void branchesOverlapAfterOneSharedGateAndStructureCanFinishFirst() throws Exception {
        CountDownLatch both = new CountDownLatch(2), releaseFirst = new CountDownLatch(1);
        AtomicReference<String> parent = new AtomicReference<>(), child = new AtomicReference<>(), model = new AtomicReference<>();
        when(identity.collectAfterIdentity(anyString(), anyString(), same(resolved), any())).thenAnswer(call -> {
            parent.set(Thread.currentThread().getName());
            child.set(source.submit(() -> Thread.currentThread().getName()).get(3, TimeUnit.SECONDS));
            model.set(llm.submit(() -> Thread.currentThread().getName()).get(3, TimeUnit.SECONDS));
            both.countDown(); assertTrue(both.await(3, TimeUnit.SECONDS));
            assertTrue(releaseFirst.await(3, TimeUnit.SECONDS));
            return first(call.getArgument(1), true);
        });
        when(structure.collectAfterIdentity(anyString(), anyString(), same(resolved), any())).thenAnswer(call -> {
            both.countDown(); assertTrue(both.await(3, TimeUnit.SECONDS)); return third(call.getArgument(1));
        });
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        try {
            assertTrue(both.await(3, TimeUnit.SECONDS));
            await(() -> node(submission.taskId(), "structure") == NodeStatus.COMPLETED);
            assertEquals(NodeStatus.RUNNING, node(submission.taskId(), "identity"));
            assertFalse(submission.result().toCompletableFuture().isDone());
        } finally { releaseFirst.countDown(); }
        CollectionResult result = value(submission);
        assertEquals(TaskStatus.PARTIAL, tasks.getTask(submission.taskId()).status());
        assertEquals(result, tasks.getTaskResult(submission.taskId()).orElseThrow());
        assertEquals("COLLECTED", result.status());
        assertEquals("COMPLETED", result.analysis().status());
        assertTrue(result.analysis().answer().contains("第一步正文"));
        assertTrue(result.analysis().answer().contains("结构清单"));
        assertTrue(result.analysis().answer().contains("生物学正文"));
        assertEquals(List.of("1.1", "2.1", "2.2", "2.3", "3.1", "3.2"), result.analysis().sections().stream().map(SectionAnalysis::id).toList());
        assertEquals(List.of("hgnc", "uniprot", "ensembl", "pubmed-annual", "pubmed-search", "pubmed", "rcsb", "pdbe"), result.sources().stream().map(SourceResult::source).toList());
        assertEquals(3, result.analysis().inputCoverage().size());
        assertTrue(result.analysis().interpretationGuide().has("identity_rules"));
        assertTrue(result.analysis().interpretationGuide().has("structure_rules"));
        assertTrue(result.analysis().interpretationGuide().has("biology_rules"));
        verify(identity).resolveIdentity(eq("MRGPRX2"), any());
        verify(identity, never()).collect(anyString(), anyString(), any());
        verify(structure).collectAfterIdentity(eq("MRGPRX2"), eq(submission.taskId()), same(resolved), any());
        assertTrue(parent.get().startsWith("research-workflow-"));
        assertTrue(child.get().startsWith("research-source-"));
        assertTrue(model.get().startsWith("research-llm-"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "biology"));
        assertTrue(tasks.getTask(submission.taskId()).nodes().stream().filter(n -> !Set.of("identity", "biology", "structure").contains(n.nodeId()))
                .allMatch(n -> n.status() == NodeStatus.SKIPPED));
    }

    @Test void oneWorkflowWorkerDoesNotWaitOnItsOwnQueuedBranches() throws Exception {
        replaceWorkflow(configuration.workflowExecutor(1, 3));
        var submission = orchestrator.submit("MRGPRX2");
        assertEquals("COMPLETED", value(submission).analysis().status());
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "structure"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "biology"));
    }

    @Test void twoConcurrentTasksDoNotDeadlockTheirParentWorkers() throws Exception {
        CountDownLatch gates = new CountDownLatch(2);
        when(identity.resolveIdentity(anyString(), any())).thenAnswer(call -> {
            gates.countDown(); assertTrue(gates.await(3, TimeUnit.SECONDS)); return resolved;
        });
        var one = orchestrator.submit("MRGPRX2"); var two = orchestrator.submit("MRGPRX2");
        assertEquals("COMPLETED", value(one).analysis().status());
        assertEquals("COMPLETED", value(two).analysis().status());
        assertNotEquals(one.taskId(), two.taskId());
        verify(identity, times(2)).resolveIdentity(anyString(), any());
    }

    @Test void unresolvedGateStopsBothBranchesAndPreservesDiagnostics() throws Exception {
        when(identity.resolveIdentity(anyString(), any())).thenReturn(new TargetIdentityResolver.Resolved(null, resolved.sources(), "身份不明确"));
        var submission = orchestrator.submit("UNKNOWN");
        assertNull(value(submission).identity());
        assertEquals(TaskStatus.FAILED, tasks.getTask(submission.taskId()).status());
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), "identity"));
        assertEquals(NodeStatus.SKIPPED, node(submission.taskId(), "structure"));
        verifyNoInteractions(structure, agent, biology, biologyAgent);
        verify(identity, never()).collectAfterIdentity(anyString(), anyString(), any(), any());
    }

    @Test void gateExceptionEndsTaskWithoutExposingInternalText() throws Exception {
        when(identity.resolveIdentity(anyString(), any())).thenThrow(new IllegalStateException("private details"));
        var submission = orchestrator.submit("MRGPRX2");
        assertInstanceOf(IllegalStateException.class, failure(submission));
        assertEquals(TaskStatus.FAILED, tasks.getTask(submission.taskId()).status());
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), "identity"));
        assertFalse(tasks.getTask(submission.taskId()).toString().contains("private details"));
        verifyNoInteractions(structure, agent, biology, biologyAgent);
    }

    @Test void firstBranchExceptionDoesNotDiscardStructureResult() throws Exception {
        when(identity.collectAfterIdentity(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException("secret"));
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), "identity"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "structure"));
        assertEquals(TaskStatus.PARTIAL, tasks.getTask(submission.taskId()).status());
        assertTrue(result.analysis().answer().contains("结构清单"));
        assertTrue(result.sources().stream().anyMatch(s -> s.source().equals("pdbe")));
        assertFalse(result.toString().contains("secret"));
    }

    @Test void structureCollectionExceptionDoesNotDiscardFirstChapter() throws Exception {
        when(structure.collectAfterIdentity(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException("secret"));
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "identity"));
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), "structure"));
        assertTrue(result.analysis().answer().contains("第一步正文"));
        assertEquals("FAILED", result.analysis().status());
        verifyNoInteractions(agent);
        assertFalse(result.toString().contains("secret"));
    }

    @Test void structureAgentExceptionKeepsCollectedRawData() throws Exception {
        when(agent.analyze(any(CollectionResult.class), any())).thenThrow(new IllegalStateException("secret"));
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals(NodeStatus.PARTIAL, node(submission.taskId(), "structure"));
        assertTrue(result.sources().stream().anyMatch(s -> s.source().equals("pdbe")));
        assertFalse(result.toString().contains("secret"));
    }

    @Test void biologyCollectionExceptionPreservesBothOtherChaptersWithoutStartingItsAgent() throws Exception {
        when(biology.collectAfterIdentity(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException("private-biology-error"));
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), "biology"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "identity"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "structure"));
        assertTrue(result.analysis().answer().contains("第一步正文")); assertTrue(result.analysis().answer().contains("结构清单"));
        assertFalse(result.toString().contains("private-biology-error")); verifyNoInteractions(biologyAgent);
    }

    @Test void biologyAgentExceptionKeepsPubmedDataAndMarksOnlyItsBranchPartial() throws Exception {
        when(biologyAgent.analyze(any(CollectionResult.class), any())).thenThrow(new IllegalStateException("private-model-error"));
        var submission = orchestrator.submit("MRGPRX2"); CollectionResult result = value(submission);
        assertEquals(NodeStatus.PARTIAL, node(submission.taskId(), "biology"));
        assertTrue(result.sources().stream().anyMatch(s -> s.source().equals("pubmed-annual")));
        assertTrue(result.sources().stream().anyMatch(s -> s.source().equals("pubmed")));
        assertTrue(result.analysis().sections().stream().anyMatch(s -> s.id().equals("2") && s.status().equals("FAILED")));
        assertEquals(TaskStatus.PARTIAL, tasks.getTask(submission.taskId()).status());
        assertFalse(result.toString().contains("private-model-error"));
    }

    @Test void biologyCannotAnalyzeEvidenceForAnotherTask() throws Exception {
        when(biology.collectAfterIdentity(anyString(), anyString(), any(), any())).thenReturn(second("other-task"));
        var submission = orchestrator.submit("MRGPRX2"); CollectionResult result = value(submission);
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), "biology")); verifyNoInteractions(biologyAgent);
        assertTrue(result.analysis().answer().contains("第一步正文")); assertTrue(result.analysis().answer().contains("结构清单"));
    }

    @Test void biologyTimeoutRetainsItsAnnualTableAndOtherChapters() throws Exception {
        when(biologyAgent.analyze(any(CollectionResult.class), any())).thenReturn(new Analysis("TIMED_OUT", "年度 | 数量\n2025 | 3 [pubmed-annual:1]", 1,
                "模型超时，年度表已保留", List.of(), List.of(new SectionAnalysis("2.3", "研究热度", "TIMED_OUT", "2025 | 3", 1, "超时", List.of())), null));
        var submission = orchestrator.submit("MRGPRX2"); CollectionResult result = value(submission);
        assertEquals(NodeStatus.PARTIAL, node(submission.taskId(), "biology")); assertEquals("TIMED_OUT", result.analysis().status());
        assertTrue(result.analysis().answer().contains("2025 | 3")); assertTrue(result.analysis().answer().contains("第一步正文"));
        assertTrue(result.analysis().answer().contains("结构清单")); assertEquals(result, tasks.getTaskResult(submission.taskId()).orElseThrow());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void biologyToolEvidenceSurvivesSuccessfulOrFailedAnalysisAlongsideStructureTools(boolean failed) throws Exception {
        SourceResult biologyTool = new SourceResult("biology-tools", failed ? SourceStatus.FAILED : SourceStatus.SUCCESS, !failed, 1,
                List.of(json.createObjectNode().put("evidenceId", "biology-tools:1").put("status", failed ? "FAILED" : "SUCCESS")),
                json.createObjectNode(), List.of(), List.of());
        SourceResult structureTool = source("structure-tools");
        Analysis bioBase = analysis("biology", true), structureBase = analysis("structure", true);
        when(biologyAgent.analyze(any(CollectionResult.class), any())).thenReturn(new Analysis(failed ? "FAILED" : bioBase.status(),
                bioBase.answer() + "[biology-tools:1]", 1, bioBase.message(), bioBase.inputCoverage(), bioBase.sections(), bioBase.interpretationGuide(), List.of(biologyTool)));
        when(agent.analyze(any(CollectionResult.class), any())).thenReturn(new Analysis(structureBase.status(), structureBase.answer(), 1,
                structureBase.message(), structureBase.inputCoverage(), structureBase.sections(), structureBase.interpretationGuide(), List.of(structureTool)));
        var submission = orchestrator.submit("MRGPRX2"); CollectionResult result = value(submission);
        assertTrue(result.sources().containsAll(List.of(biologyTool, structureTool)));
        assertEquals(List.of(biologyTool, structureTool), result.analysis().toolSources());
        assertEquals(failed ? NodeStatus.PARTIAL : NodeStatus.COMPLETED, node(submission.taskId(), "biology"));
        CollectionResult restored = json.readValue(json.writeValueAsString(tasks.getTaskResult(submission.taskId()).orElseThrow()), CollectionResult.class);
        assertEquals("biology-tools", restored.analysis().toolSources().get(0).source());
        assertTrue(restored.analysis().answer().contains("[biology-tools:1]"));
        assertEquals(result.sources().size(), result.sources().stream().map(SourceResult::source).distinct().count());
    }

    @Test void allThreeBranchesCanOverlapAndAreMergedInChapterOrderRatherThanCompletionOrder() throws Exception {
        replaceWorkflow(configuration.workflowExecutor(3, 8));
        CountDownLatch entered = new CountDownLatch(3), releaseFirst = new CountDownLatch(1), releaseBiology = new CountDownLatch(1);
        when(identity.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            entered.countDown(); assertTrue(entered.await(3, TimeUnit.SECONDS)); uninterruptible(releaseFirst); return first(call.getArgument(1), true);
        });
        when(biology.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            entered.countDown(); assertTrue(entered.await(3, TimeUnit.SECONDS)); uninterruptible(releaseBiology); return second(call.getArgument(1));
        });
        when(structure.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            entered.countDown(); assertTrue(entered.await(3, TimeUnit.SECONDS)); return third(call.getArgument(1));
        });
        var submission = orchestrator.submit("MRGPRX2");
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS)); await(() -> node(submission.taskId(), "structure") == NodeStatus.COMPLETED);
            assertEquals(NodeStatus.RUNNING, node(submission.taskId(), "biology"));
            releaseBiology.countDown(); await(() -> node(submission.taskId(), "biology") == NodeStatus.COMPLETED);
            assertFalse(submission.result().toCompletableFuture().isDone());
        } finally { releaseFirst.countDown(); releaseBiology.countDown(); }
        CollectionResult result = value(submission);
        assertEquals(List.of("1.1", "2.1", "2.2", "2.3", "3.1", "3.2"), result.analysis().sections().stream().map(SectionAnalysis::id).toList());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void cancellationOrShutdownWhileBiologyIsRunningPreventsItsAgentAndLateResult(boolean shutdown) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), exited = new CountDownLatch(1);
        when(biology.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            entered.countDown(); uninterruptible(release);
            assertTrue(((BooleanSupplier) call.getArgument(3)).getAsBoolean()); exited.countDown(); return second(call.getArgument(1));
        });
        var submission = orchestrator.submit("MRGPRX2");
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS)); await(() -> node(submission.taskId(), "structure") == NodeStatus.COMPLETED);
            if (shutdown) orchestrator.shutdown(); else orchestrator.cancelTask(submission.taskId());
            assertInstanceOf(CancellationException.class, failure(submission));
        } finally { release.countDown(); }
        assertTrue(exited.await(3, TimeUnit.SECONDS)); verifyNoInteractions(biologyAgent);
        assertEquals(shutdown ? NodeStatus.INTERRUPTED : NodeStatus.CANCELLED, node(submission.taskId(), "biology"));
        assertTrue(tasks.getTaskResult(submission.taskId()).isEmpty());
    }

    @Test void persistsAgentToolEvidenceAndPropagatesIncompleteToolCalls() throws Exception {
        SourceResult tool = new SourceResult("structure-tools", SourceStatus.FAILED, false, 1,
                List.of(json.createObjectNode().put("evidenceId", "structure-tools:1").put("status", "FAILED")),
                json.createObjectNode(), List.of(), List.of("工具调用失败"));
        Analysis base = analysis("structure", true);
        when(agent.analyze(any(CollectionResult.class), any())).thenReturn(new Analysis(base.status(), base.answer(), base.elapsedMs(),
                base.message(), base.inputCoverage(), base.sections(), base.interpretationGuide(), List.of(tool)));
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertTrue(result.sources().contains(tool));
        assertEquals(List.of(tool), result.analysis().toolSources());
        assertEquals(NodeStatus.PARTIAL, node(submission.taskId(), "structure"));
        assertEquals("PARTIAL", result.status());
        CollectionResult restored = json.readValue(json.writeValueAsString(tasks.getTaskResult(submission.taskId()).orElseThrow()), CollectionResult.class);
        assertEquals("structure-tools", restored.analysis().toolSources().get(0).source());
    }

    @Test void partialCollectionAndFailedAnalysisAreNotMarkedCompleted() throws Exception {
        when(identity.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> first(call.getArgument(1), false));
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals("PARTIAL", result.status());
        assertEquals("FAILED", result.analysis().status());
        assertEquals(NodeStatus.PARTIAL, node(submission.taskId(), "identity"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), "structure"));
    }

    @Test void timedOutStructureAnalysisKeepsDeterministicTableAndOtherChapter() throws Exception {
        when(agent.analyze(any(CollectionResult.class), any())).thenReturn(new Analysis("TIMED_OUT", "结构清单[pdbe:1]", 1,
                "模型超时", List.of(), List.of(new SectionAnalysis("3.2", "结构分析", "TIMED_OUT", "", 1, "模型超时", List.of())), null));
        var submission = orchestrator.submit("MRGPRX2");
        Analysis result = value(submission).analysis();
        assertEquals("TIMED_OUT", result.status());
        assertTrue(result.answer().contains("结构清单"));
        assertTrue(result.answer().contains("第一步正文"));
        assertEquals(NodeStatus.PARTIAL, node(submission.taskId(), "structure"));
    }

    @Test void allThreeBranchesFailWithDiagnosticResultAndFailedTask() throws Exception {
        when(identity.collectAfterIdentity(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException());
        when(structure.collectAfterIdentity(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException());
        when(biology.collectAfterIdentity(anyString(), anyString(), any(), any())).thenThrow(new IllegalStateException());
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals(TaskStatus.FAILED, tasks.getTask(submission.taskId()).status());
        assertEquals(resolved.sources(), result.sources());
        assertEquals("FAILED", result.analysis().status());
        assertEquals(result, tasks.getTaskResult(submission.taskId()).orElseThrow());
    }

    @ParameterizedTest @ValueSource(ints = {2, 3, 4})
    void rejectedBranchIsRecordedWithoutRetryAndSiblingStillRuns(int rejectedSubmission) throws Exception {
        AtomicInteger count = new AtomicInteger();
        replaceWorkflow(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4)) {
            @Override public void execute(Runnable work) {
                if (count.incrementAndGet() == rejectedSubmission) throw new RejectedExecutionException();
                super.execute(work);
            }
        });
        var submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = value(submission);
        assertEquals(NodeStatus.FAILED, node(submission.taskId(), rejectedSubmission == 2 ? "identity" : rejectedSubmission == 3 ? "biology" : "structure"));
        assertEquals(NodeStatus.COMPLETED, node(submission.taskId(), rejectedSubmission == 2 ? "structure" : "identity"));
        assertEquals(TaskStatus.PARTIAL, tasks.getTask(submission.taskId()).status());
        assertEquals("FAILED", result.analysis().status());
    }

    @Test void saturatedRootSubmissionFailsWithoutRunningOnCaller() throws Exception {
        replaceWorkflow(configuration.workflowExecutor(1, 1));
        CountDownLatch release = blockWorker();
        var queued = orchestrator.submit("MRGPRX2"); var rejected = orchestrator.submit("BRCA1");
        assertInstanceOf(RejectedExecutionException.class, failure(rejected));
        assertEquals(TaskStatus.FAILED, tasks.getTask(rejected.taskId()).status());
        verify(identity, never()).resolveIdentity(anyString(), any());
        orchestrator.cancelTask(queued.taskId()); release.countDown();
    }

    @Test void queuedCancellationPreventsGateAndBranches() throws Exception {
        replaceWorkflow(configuration.workflowExecutor(1, 2));
        CountDownLatch release = blockWorker();
        var submission = orchestrator.submit("MRGPRX2");
        orchestrator.cancelTask(submission.taskId());
        assertInstanceOf(CancellationException.class, failure(submission));
        release.countDown(); workflow.submit(() -> {}).get(3, TimeUnit.SECONDS);
        verify(identity, never()).resolveIdentity(anyString(), any());
        verifyNoInteractions(structure, agent, biology, biologyAgent);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void cancellingOrStoppingBothRunningBranchesRejectsTheirLateResults(boolean shutdown) throws Exception {
        CountDownLatch both = new CountDownLatch(2), release = new CountDownLatch(1), exited = new CountDownLatch(2);
        when(identity.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            both.countDown(); uninterruptible(release);
            assertTrue(((BooleanSupplier) call.getArgument(3)).getAsBoolean()); exited.countDown(); return first(call.getArgument(1), true);
        });
        when(structure.collectAfterIdentity(anyString(), anyString(), any(), any())).thenAnswer(call -> {
            both.countDown(); uninterruptible(release); exited.countDown(); return third(call.getArgument(1));
        });
        var submission = orchestrator.submit("MRGPRX2");
        try {
            assertTrue(both.await(3, TimeUnit.SECONDS));
            if (shutdown) orchestrator.shutdown(); else orchestrator.cancelTask(submission.taskId());
            assertInstanceOf(CancellationException.class, failure(submission));
        } finally { release.countDown(); }
        assertTrue(exited.await(3, TimeUnit.SECONDS));
        assertEquals(shutdown ? TaskStatus.INTERRUPTED : TaskStatus.CANCELLED, tasks.getTask(submission.taskId()).status());
        assertEquals(shutdown ? NodeStatus.INTERRUPTED : NodeStatus.CANCELLED, node(submission.taskId(), "identity"));
        assertEquals(shutdown ? NodeStatus.INTERRUPTED : NodeStatus.CANCELLED, node(submission.taskId(), "structure"));
        assertTrue(tasks.getTaskResult(submission.taskId()).isEmpty());
        verifyNoInteractions(agent);
    }

    @Test void shutdownEndsQueuedTasksAndStopsAdmission() throws Exception {
        replaceWorkflow(configuration.workflowExecutor(1, 2));
        CountDownLatch release = blockWorker(); var submission = orchestrator.submit("MRGPRX2");
        orchestrator.shutdown();
        assertInstanceOf(CancellationException.class, failure(submission));
        assertEquals(TaskStatus.INTERRUPTED, tasks.getTask(submission.taskId()).status());
        assertThrows(RejectedExecutionException.class, () -> orchestrator.submit("BRCA1"));
        release.countDown();
    }

    @Test void cancellationDuringGatePreventsBothContinuations() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), exited = new CountDownLatch(1);
        when(identity.resolveIdentity(anyString(), any())).thenAnswer(call -> {
            entered.countDown(); uninterruptible(release); exited.countDown(); return resolved;
        });
        var submission = orchestrator.submit("MRGPRX2");
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            orchestrator.cancelTask(submission.taskId());
            assertInstanceOf(CancellationException.class, failure(submission));
        } finally { release.countDown(); }
        assertTrue(exited.await(3, TimeUnit.SECONDS));
        verifyNoInteractions(structure, agent, biology, biologyAgent);
        verify(identity, never()).collectAfterIdentity(anyString(), anyString(), any(), any());
        assertEquals(TaskStatus.CANCELLED, tasks.getTask(submission.taskId()).status());
    }

    private void replaceWorkflow(ExecutorService replacement) throws Exception {
        orchestrator.shutdown(); workflow.shutdownNow(); assertTrue(workflow.awaitTermination(3, TimeUnit.SECONDS));
        workflow = replacement; orchestrator = new ResearchOrchestrator(tasks, identity, structure, agent, biology, biologyAgent, workflow);
    }
    private CountDownLatch blockWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        workflow.execute(() -> { entered.countDown(); uninterruptible(release); });
        assertTrue(entered.await(3, TimeUnit.SECONDS)); return release;
    }
    private void uninterruptible(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try { if (!latch.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timeout"); break; }
            catch (InterruptedException ignored) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
    private NodeStatus node(String taskId, String id) { return tasks.getTask(taskId).nodes().stream().filter(n -> n.nodeId().equals(id)).findFirst().orElseThrow().status(); }
    private void await(BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 300; i++) { if (condition.getAsBoolean()) return; Thread.sleep(10); }
        fail("状态未在限定时间内更新");
    }
    private CollectionResult value(ResearchOrchestrator.Submission submission) throws Exception { return submission.result().toCompletableFuture().get(5, TimeUnit.SECONDS); }
    private Throwable failure(ResearchOrchestrator.Submission submission) { return assertThrows(ExecutionException.class, () -> value(submission)).getCause(); }
    private SourceResult source(String name) { return new SourceResult(name, SourceStatus.SUCCESS, true, 1,
            List.of(json.createObjectNode().put("identifier", "7VV6").put("pdbId", "7vv6")), json.createObjectNode(), List.of(), List.of()); }
    private CollectionResult first(String id, boolean complete) {
        List<SourceResult> sources = new ArrayList<>(resolved.sources()); sources.add(source("ensembl"));
        return new CollectionResult(id, "MRGPRX2", complete ? "COLLECTED" : "PARTIAL", verified, 1, "第一步结果", sources, List.of(), analysis("identity", complete));
    }
    private CollectionResult third(String id) {
        List<SourceResult> sources = new ArrayList<>(resolved.sources()); sources.add(source("rcsb")); sources.add(source("pdbe"));
        return new CollectionResult(id, "MRGPRX2", "COLLECTED", verified, 1, "结构采集完成", sources, List.of(), null);
    }
    private CollectionResult second(String id) {
        List<SourceResult> sources = new ArrayList<>(resolved.sources());
        sources.add(source("pubmed-annual")); sources.add(source("pubmed-search")); sources.add(source("pubmed"));
        return new CollectionResult(id, "MRGPRX2", "COLLECTED", verified, 1, "生物学采集完成", sources, List.of(), null);
    }
    private Analysis analysis(String node, boolean complete) {
        String answer = complete ? node.equals("identity") ? "第一步正文[uniprot:1]" : node.equals("biology") ? "生物学正文[pubmed:1]" : "结构清单[pdbe:1]" : "";
        List<SectionAnalysis> sections = node.equals("identity")
                ? List.of(new SectionAnalysis("1.1", "身份档案", complete ? "COMPLETED" : "FAILED", answer, 1, "说明", List.of()))
                : node.equals("biology") ? List.of(new SectionAnalysis("2.1", "功能通路", "COMPLETED", answer, 1, "说明", List.of()),
                        new SectionAnalysis("2.2", "表型家族", "COMPLETED", answer, 1, "说明", List.of()),
                        new SectionAnalysis("2.3", "研究热度", "COMPLETED", answer, 1, "说明", List.of()))
                : List.of(new SectionAnalysis("3.1", "结构清单", "COMPLETED", answer, 1, "说明", List.of()),
                        new SectionAnalysis("3.2", "结构分析", "COMPLETED", answer, 1, "说明", List.of()));
        var guide = json.createObjectNode(); guide.putObject("rules").put("source", "https://example.org/" + node);
        return new Analysis(complete ? "COMPLETED" : "FAILED", answer, 1, "分析状态",
                List.of(new InputCoverage(node.equals("identity") ? "uniprot" : node.equals("biology") ? "pubmed" : "pdbe", 1, 1, false, false, 1, false, null)), sections, guide);
    }
}
