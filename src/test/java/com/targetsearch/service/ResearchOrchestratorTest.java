package com.targetsearch.service;

import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.task.*;
import com.targetsearch.task.TaskRepository.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResearchOrchestratorTest {
    private final ConcurrentMap<String, StoredTask> stored = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CollectionResult> results = new ConcurrentHashMap<>();
    private final TaskRepository repository = new TaskRepository() {
        public boolean create(ResearchTask task) {
            return stored.putIfAbsent(task.taskId(), new StoredTask(task, 1)) == null;
        }
        public Optional<StoredTask> findById(String id) { return Optional.ofNullable(stored.get(id)); }
        public Optional<CollectionResult> findResultById(String id) { return Optional.ofNullable(results.get(id)); }
        public UpdateResult compareAndSet(ResearchTask task, long version, CollectionResult result) {
            StoredTask current = stored.get(task.taskId());
            if (current == null) return UpdateResult.NOT_FOUND;
            if (current.version() != version) return UpdateResult.VERSION_CONFLICT;
            if (!stored.replace(task.taskId(), current, new StoredTask(task, version + 1))) return UpdateResult.VERSION_CONFLICT;
            if (result != null) results.put(task.taskId(), result);
            return UpdateResult.UPDATED;
        }
    };
    private final TaskService tasks = new TaskService(repository);
    private final IdentityCollectionService identity = mock(IdentityCollectionService.class);
    private final CollectionConfiguration configuration = new CollectionConfiguration();
    private final ExecutorService workflow = configuration.workflowExecutor(1, 1);
    private final ExecutorService source = configuration.collectionExecutor(1, 2);
    private final ExecutorService llm = configuration.llmExecutor(1, 2);
    private final ResearchOrchestrator orchestrator = new ResearchOrchestrator(tasks, identity, workflow);

    @AfterEach void stop() throws Exception {
        orchestrator.shutdown();
        workflow.shutdownNow();
        source.shutdownNow();
        llm.shutdownNow();
        assertTrue(workflow.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(source.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(llm.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test void returnsImmediatelyAndRunsParentAndChildrenInSeparatePools() throws Exception {
        CountDownLatch release = blockWorker();
        AtomicReference<String> parentName = new AtomicReference<>();
        AtomicReference<String> sourceName = new AtomicReference<>();
        AtomicReference<String> llmName = new AtomicReference<>();
        when(identity.collect(anyString(), anyString(), any())).thenAnswer(call -> {
            parentName.set(Thread.currentThread().getName());
            sourceName.set(source.submit(() -> Thread.currentThread().getName()).get(3, TimeUnit.SECONDS));
            llmName.set(llm.submit(() -> Thread.currentThread().getName()).get(3, TimeUnit.SECONDS));
            return result(call.getArgument(1), true);
        });
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        assertEquals(TaskStatus.QUEUED, tasks.getTask(submission.taskId()).status());
        assertFalse(submission.result().toCompletableFuture().isDone());
        release.countDown();
        CollectionResult result = submission.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(submission.taskId(), result.requestId());
        assertEquals(result, tasks.getTaskResult(submission.taskId()).orElseThrow());
        assertTrue(parentName.get().startsWith("research-workflow-"));
        assertTrue(sourceName.get().startsWith("research-source-"));
        assertTrue(llmName.get().startsWith("research-llm-"));
        ResearchTask task = tasks.getTask(submission.taskId());
        assertEquals(TaskStatus.PARTIAL, task.status());
        assertEquals(NodeStatus.COMPLETED, task.nodes().get(0).status());
        assertTrue(task.nodes().stream().skip(1).allMatch(n -> n.status() == NodeStatus.SKIPPED));
    }

    @Test void keepsPartialCollectionAndModelFailureVisible() throws Exception {
        when(identity.collect(anyString(), anyString(), any())).thenAnswer(call -> result(call.getArgument(1), false));
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        CollectionResult result = submission.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("FAILED", result.analysis().status());
        assertEquals(TaskStatus.PARTIAL, tasks.getTask(submission.taskId()).status());
        assertEquals(NodeStatus.PARTIAL, tasks.getTask(submission.taskId()).nodes().get(0).status());
    }

    @Test void identityFailureStopsLaterStepsButReturnsDiagnosticResult() throws Exception {
        when(identity.collect(anyString(), anyString(), any())).thenAnswer(call -> new CollectionResult(
                call.getArgument(1), "UNKNOWN", "IDENTITY_UNRESOLVED", null, 1, "身份不明确", List.of(), List.of(), null));
        ResearchOrchestrator.Submission submission = orchestrator.submit("UNKNOWN");
        assertNull(submission.result().toCompletableFuture().get(5, TimeUnit.SECONDS).identity());
        ResearchTask task = tasks.getTask(submission.taskId());
        assertEquals(TaskStatus.FAILED, task.status());
        assertEquals(NodeStatus.FAILED, task.nodes().get(0).status());
        assertTrue(task.nodes().stream().skip(1).allMatch(n -> n.status() == NodeStatus.SKIPPED));
    }

    @Test void unexpectedExceptionEndsTaskWithoutLeakingExceptionTextIntoSnapshot() throws Exception {
        when(identity.collect(anyString(), anyString(), any())).thenThrow(new IllegalStateException("private details"));
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        assertInstanceOf(IllegalStateException.class, failure(submission));
        ResearchTask task = tasks.getTask(submission.taskId());
        assertEquals(TaskStatus.FAILED, task.status());
        assertEquals(NodeStatus.FAILED, task.nodes().get(0).status());
        assertFalse(task.nodes().get(0).errorMessage().contains("private details"));
    }

    @Test void saturatedPoolFailsSubmissionInsteadOfRunningOnCaller() throws Exception {
        CountDownLatch release = blockWorker();
        ResearchOrchestrator.Submission queued = orchestrator.submit("MRGPRX2");
        ResearchOrchestrator.Submission rejected = orchestrator.submit("BRCA1");
        assertInstanceOf(RejectedExecutionException.class, failure(rejected));
        assertEquals(TaskStatus.FAILED, tasks.getTask(rejected.taskId()).status());
        verifyNoInteractions(identity);
        orchestrator.cancelTask(queued.taskId());
        release.countDown();
    }

    @Test void queuedCancellationPreventsCollection() throws Exception {
        CountDownLatch release = blockWorker();
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        orchestrator.cancelTask(submission.taskId());
        assertInstanceOf(CancellationException.class, failure(submission));
        release.countDown();
        workflow.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(TaskStatus.CANCELLED, tasks.getTask(submission.taskId()).status());
        verifyNoInteractions(identity);
    }

    @Test void runningCancellationIsObservedAndLateResultsAreRejected() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(identity.collect(anyString(), anyString(), any())).thenAnswer(call -> {
            BooleanSupplier cancelled = call.getArgument(2);
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            assertTrue(cancelled.getAsBoolean());
            return result(call.getArgument(1), true);
        });
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        orchestrator.cancelTask(submission.taskId());
        assertInstanceOf(CancellationException.class, failure(submission));
        release.countDown();
        workflow.submit(() -> {}).get(5, TimeUnit.SECONDS);
        ResearchTask task = tasks.getTask(submission.taskId());
        assertEquals(TaskStatus.CANCELLED, task.status());
        assertEquals(NodeStatus.CANCELLED, task.nodes().get(0).status());
    }

    @Test void shutdownEndsQueuedTasksAndStopsAcceptingNewTasks() throws Exception {
        CountDownLatch release = blockWorker();
        ResearchOrchestrator.Submission submission = orchestrator.submit("MRGPRX2");
        orchestrator.shutdown();
        assertInstanceOf(CancellationException.class, failure(submission));
        assertEquals(TaskStatus.INTERRUPTED, tasks.getTask(submission.taskId()).status());
        int count = stored.size();
        assertThrows(RejectedExecutionException.class, () -> orchestrator.submit("BRCA1"));
        assertEquals(count, stored.size());
        release.countDown();
    }

    private CountDownLatch blockWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        workflow.execute(() -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        return release;
    }

    private Throwable failure(ResearchOrchestrator.Submission submission) {
        return assertThrows(ExecutionException.class,
                () -> submission.result().toCompletableFuture().get(5, TimeUnit.SECONDS)).getCause();
    }

    private CollectionResult result(String requestId, boolean complete) {
        Identity resolved = new Identity("MRGPRX2", "HGNC:17983", "ENSG00000183695", "Q96LB1", 9606,
                "Homo sapiens", true, List.of());
        Analysis analysis = new Analysis(complete ? "COMPLETED" : "FAILED", complete ? "正文" : "", 1,
                "分析状态", List.of(), List.of(), null);
        return new CollectionResult(requestId, "MRGPRX2", complete ? "COLLECTED" : "PARTIAL", resolved,
                1, "第一步执行结果", List.of(), List.of(), analysis);
    }
}
