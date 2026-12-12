package com.targetsearch.service;

import com.targetsearch.task.*;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.task.TaskRepository.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TaskServiceTest {
    private final MemoryRepository repository = new MemoryRepository();
    private final TaskService service = new TaskService(repository);

    @Test void createsSevenStepsWithoutExecutingThem() {
        ResearchTask task = service.createTask(" MRGPRX2 ");
        assertEquals("MRGPRX2", task.target());
        assertEquals(TaskStatus.QUEUED, task.status());
        assertEquals(task, service.getTask(task.taskId()));
        assertNotNull(task.createdAt());
        assertEquals(task.createdAt(), task.updatedAt());
        assertNull(task.startedAt());
        assertNull(task.finishedAt());
        assertEquals(List.of("identity", "biology", "structure", "indication", "competition", "strategy", "assessment"),
                task.nodes().stream().map(NodeExecution::nodeId).toList());
        assertEquals(NodeStatus.QUEUED, task.nodes().get(0).status());
        assertTrue(task.nodes().stream().skip(1).allMatch(n -> n.status() == NodeStatus.BLOCKED));
        assertTrue(task.nodes().stream().allMatch(n -> n.attempt() == 0 && n.elapsedMs() == 0 && n.startedAt() == null));
        assertNotEquals(task.taskId(), service.createTask("MRGPRX2").taskId());
    }

    @Test void rejectsInvalidInputAndMissingTasks() {
        for (String target : new String[]{null, "", " ", "<script>", "x".repeat(81)}) {
            assertThrows(IllegalArgumentException.class, () -> service.createTask(target));
        }
        assertThrows(IllegalArgumentException.class, () -> service.getTask(" "));
        assertThrows(NoSuchElementException.class, () -> service.getTask("missing"));
        assertThrows(NoSuchElementException.class, () -> service.cancelTask("missing"));
    }

    @Test void tracksAttemptsAndTimesAndDoesNotRewriteDuplicateCallbacks() {
        String id = runningTask();
        ResearchTask started = service.updateNodeStatus(id, "identity", 0, NodeStatus.RUNNING, "采集中", null);
        NodeExecution node = started.nodes().get(0);
        assertEquals(1, node.attempt());
        assertNotNull(node.startedAt());
        assertNull(node.finishedAt());
        ResearchTask completed = service.updateNodeStatus(id, "identity", 1, NodeStatus.COMPLETED, "完成", null);
        assertEquals(node.startedAt(), completed.nodes().get(0).startedAt());
        assertNotNull(completed.nodes().get(0).finishedAt());
        assertTrue(completed.nodes().get(0).elapsedMs() >= 0);
        long version = repository.findById(id).orElseThrow().version();
        assertEquals(completed, service.updateNodeStatus(id, "identity", 1, NodeStatus.COMPLETED, "重复回调", null));
        assertEquals(version, repository.findById(id).orElseThrow().version());
        assertThrows(IllegalStateException.class,
                () -> service.updateNodeStatus(id, "identity", 0, NodeStatus.COMPLETED, "旧回调", null));
    }

    @Test void rejectsIllegalTransitionsAndPrematureCompletion() {
        ResearchTask queued = service.createTask("MRGPRX2");
        String id = queued.taskId();
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.COMPLETED, "错误"));
        assertThrows(IllegalStateException.class,
                () -> service.updateNodeStatus(id, "identity", 0, NodeStatus.RUNNING, "错误", null));
        service.updateTaskStatus(id, TaskStatus.RUNNING, "开始");
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.QUEUED, "退回"));
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.COMPLETED, "过早完成"));
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.PARTIAL, "过早完成"));
        assertThrows(IllegalStateException.class,
                () -> service.updateNodeStatus(id, "biology", 0, NodeStatus.RUNNING, "依赖未就绪", null));
        assertThrows(IllegalStateException.class,
                () -> service.updateNodeStatus(id, "identity", 0, NodeStatus.COMPLETED, "未开始", null));
        assertThrows(IllegalArgumentException.class,
                () -> service.updateNodeStatus(id, "identity", 0, NodeStatus.FAILED, "失败", null));
        assertThrows(NoSuchElementException.class,
                () -> service.updateNodeStatus(id, "unknown", 0, NodeStatus.QUEUED, "未知步骤", null));
    }

    @Test void onlyExplicitlyCompletesTaskAfterAllStepsFinish() {
        String id = runningTask();
        for (NodeExecution node : service.getTask(id).nodes()) complete(id, node.nodeId());
        assertEquals(TaskStatus.RUNNING, service.getTask(id).status());
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.PARTIAL, "应完整完成"));
        ResearchTask finished = service.updateTaskStatus(id, TaskStatus.COMPLETED, "报告已组装");
        assertNotNull(finished.finishedAt());
        assertNotNull(finished.startedAt());
        assertEquals(finished, service.updateTaskStatus(id, TaskStatus.COMPLETED, "重复通知"));
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.RUNNING, "重新开始"));
    }

    @Test void partialRequiresUsableResultsAndClosedGaps() {
        String id = runningTask();
        complete(id, "identity");
        for (NodeExecution node : service.getTask(id).nodes().subList(1, 7)) {
            service.updateNodeStatus(id, node.nodeId(), 0, NodeStatus.SKIPPED, "未接入", null);
        }
        ResearchTask partial = service.updateTaskStatus(id, TaskStatus.PARTIAL, "仅部分步骤可用");
        assertEquals(NodeStatus.COMPLETED, partial.nodes().get(0).status());
        assertTrue(partial.nodes().stream().allMatch(n -> n.status().isTerminal()));
        String noResult = runningTask();
        for (NodeExecution node : service.getTask(noResult).nodes()) {
            service.updateNodeStatus(noResult, node.nodeId(), 0, NodeStatus.SKIPPED, "跳过", null);
        }
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(noResult, TaskStatus.PARTIAL, "无可用结果"));
    }

    @ParameterizedTest
    @EnumSource(value = TaskStatus.class, names = {"CANCELLED", "TIMED_OUT", "INTERRUPTED", "FAILED"})
    void abortClosesOutstandingNodesAndPreservesSuccessfulResults(TaskStatus status) {
        String id = runningTask();
        complete(id, "identity");
        service.updateNodeStatus(id, "biology", 0, NodeStatus.QUEUED, "就绪", null);
        service.updateNodeStatus(id, "biology", 0, NodeStatus.RUNNING, "采集中", null);
        ResearchTask ended = service.updateTaskStatus(id, status, "提前结束");
        assertTrue(ended.nodes().stream().allMatch(n -> n.status().isTerminal()));
        assertEquals(NodeStatus.COMPLETED, ended.nodes().get(0).status());
        assertEquals(1, ended.nodes().get(1).attempt());
        assertNotNull(ended.nodes().get(1).finishedAt());
        if (status == TaskStatus.FAILED) {
            assertEquals(NodeStatus.CANCELLED, ended.nodes().get(1).status());
            assertEquals(NodeStatus.SKIPPED, ended.nodes().get(2).status());
        } else {
            assertEquals(status.name(), ended.nodes().get(1).status().name());
        }
        assertThrows(IllegalStateException.class,
                () -> service.updateNodeStatus(id, "biology", 1, NodeStatus.COMPLETED, "迟到结果", null));
        assertThrows(IllegalStateException.class, () -> service.updateTaskStatus(id, TaskStatus.RUNNING, "恢复"));
    }

    @Test void mergesConcurrentUpdatesToDifferentNodes() throws Exception {
        String id = runningTask();
        for (String node : List.of("biology", "structure")) {
            service.updateNodeStatus(id, node, 0, NodeStatus.QUEUED, "就绪", null);
            service.updateNodeStatus(id, node, 0, NodeStatus.RUNNING, "开始", null);
        }
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger writes = new AtomicInteger();
        repository.beforeCompare = () -> {
            if (writes.getAndIncrement() < 2) {
                try { barrier.await(5, TimeUnit.SECONDS); }
                catch (Exception e) { throw new AssertionError(e); }
            }
        };
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> biology = executor.submit(() -> service.updateNodeStatus(id, "biology", 1, NodeStatus.COMPLETED, "完成", null));
            Future<?> structure = executor.submit(() -> service.updateNodeStatus(id, "structure", 1, NodeStatus.COMPLETED, "完成", null));
            biology.get(5, TimeUnit.SECONDS);
            structure.get(5, TimeUnit.SECONDS);
            assertEquals(3, writes.get(), "两个写入发生一次版本冲突，失败方重读后合并");
            assertEquals(NodeStatus.COMPLETED, service.getTask(id).nodes().get(1).status());
            assertEquals(NodeStatus.COMPLETED, service.getTask(id).nodes().get(2).status());
        } finally { executor.shutdownNow(); }
    }

    @Test void cancellationWinningRacePreventsLateNodeUpdate() {
        String id = runningTask();
        service.updateNodeStatus(id, "identity", 0, NodeStatus.RUNNING, "开始", null);
        AtomicBoolean first = new AtomicBoolean(true);
        repository.beforeCompare = () -> {
            if (first.getAndSet(false)) service.cancelTask(id);
        };
        assertThrows(IllegalStateException.class,
                () -> service.updateNodeStatus(id, "identity", 1, NodeStatus.COMPLETED, "迟到", null));
        ResearchTask cancelled = service.getTask(id);
        assertEquals(TaskStatus.CANCELLED, cancelled.status());
        assertEquals(NodeStatus.CANCELLED, cancelled.nodes().get(0).status());
        assertEquals(cancelled, service.cancelTask(id));
    }

    @Test void boundsConflictsAndDoesNotHideStorageErrors() {
        AtomicInteger writes = new AtomicInteger();
        MemoryRepository conflicting = new MemoryRepository() {
            @Override public UpdateResult compareAndSet(ResearchTask task, long version) {
                writes.incrementAndGet();
                return UpdateResult.VERSION_CONFLICT;
            }
        };
        TaskService busyService = new TaskService(conflicting);
        String id = busyService.createTask("MRGPRX2").taskId();
        assertThrows(ConcurrentModificationException.class, () -> busyService.updateTaskStatus(id, TaskStatus.RUNNING, "开始"));
        assertEquals(8, writes.get());
        String normal = runningTask();
        IllegalStateException outage = new IllegalStateException("存储不可用");
        repository.beforeCompare = () -> { throw outage; };
        assertSame(outage, assertThrows(IllegalStateException.class, () -> service.cancelTask(normal)));
    }

    @Test void doesNotRecreateTaskDeletedBetweenReadAndWrite() {
        String id = runningTask();
        repository.beforeCompare = () -> repository.tasks.remove(id);
        assertThrows(NoSuchElementException.class, () -> service.cancelTask(id));
        assertTrue(repository.findById(id).isEmpty());
    }

    private String runningTask() {
        String id = service.createTask("MRGPRX2").taskId();
        service.updateTaskStatus(id, TaskStatus.RUNNING, "开始调研");
        return id;
    }

    private void complete(String taskId, String nodeId) {
        NodeExecution node = service.getTask(taskId).nodes().stream().filter(n -> n.nodeId().equals(nodeId)).findFirst().orElseThrow();
        if (node.status() == NodeStatus.BLOCKED) service.updateNodeStatus(taskId, nodeId, 0, NodeStatus.QUEUED, "就绪", null);
        service.updateNodeStatus(taskId, nodeId, 0, NodeStatus.RUNNING, "开始", null);
        service.updateNodeStatus(taskId, nodeId, 1, NodeStatus.COMPLETED, "完成", null);
    }

    private static class MemoryRepository implements TaskRepository {
        final ConcurrentMap<String, StoredTask> tasks = new ConcurrentHashMap<>();
        final ConcurrentMap<String, CollectionResult> results = new ConcurrentHashMap<>();
        volatile Runnable beforeCompare = () -> {};

        @Override public boolean create(ResearchTask task) {
            return tasks.putIfAbsent(task.taskId(), new StoredTask(task, 1)) == null;
        }
        @Override public Optional<StoredTask> findById(String taskId) {
            return Optional.ofNullable(tasks.get(taskId));
        }
        @Override public Optional<CollectionResult> findResultById(String taskId) {
            return Optional.ofNullable(results.get(taskId));
        }
        @Override public UpdateResult compareAndSet(ResearchTask task, long version, CollectionResult result) {
            beforeCompare.run();
            StoredTask current = tasks.get(task.taskId());
            if (current == null) return UpdateResult.NOT_FOUND;
            if (current.version() != version) return UpdateResult.VERSION_CONFLICT;
            if (!tasks.replace(task.taskId(), current, new StoredTask(task, version + 1))) return UpdateResult.VERSION_CONFLICT;
            if (result != null) results.put(task.taskId(), result);
            return UpdateResult.UPDATED;
        }
    }
}
