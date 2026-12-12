package com.targetsearch.service;

import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.task.NodeStatus;
import com.targetsearch.task.ResearchTask;
import com.targetsearch.task.TaskStatus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 异步调研入口。当前只接入第一步，其余步骤明确跳过，整体结果为部分完成。
 * 快照与第一步结果由TaskService保存到Redis，完成句柄也可供内部调用方使用。
 */
@Service
public class ResearchOrchestrator {
    private static final Logger log = LoggerFactory.getLogger(ResearchOrchestrator.class);
    private final TaskService tasks;
    private final IdentityCollectionService identity;
    private final ExecutorService executor;
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final ConcurrentMap<String, CompletableFuture<CollectionResult>> pending = new ConcurrentHashMap<>();

    public ResearchOrchestrator(TaskService tasks, IdentityCollectionService identity,
            @Qualifier("workflowExecutor") ExecutorService executor) {
        this.tasks = tasks;
        this.identity = identity;
        this.executor = executor;
    }

    /** result只读地暴露异步结果；取消应调用cancelTask，而不是取消调用方自己的Future。 */
    public record Submission(String taskId, CompletionStage<CollectionResult> result) {}

    /** 先创建任务记录，再提交后台工作；提交被拒绝时任务标记失败，结果句柄异常结束。 */
    public Submission submit(String target) {
        if (stopping.get()) throw new RejectedExecutionException("调研服务正在关闭");
        ResearchTask task = tasks.createTask(target);
        String taskId = task.taskId();
        CompletableFuture<CollectionResult> result = new CompletableFuture<>();
        pending.put(taskId, result);
        result.whenComplete((value, error) -> pending.remove(taskId, result));
        long submittedAt = System.nanoTime();
        try {
            if (stopping.get()) throw new RejectedExecutionException("调研服务正在关闭");
            executor.execute(() -> {
                long startedAt = System.nanoTime();
                try {
                    result.complete(run(taskId, submittedAt, startedAt));
                } catch (RuntimeException error) {
                    finishFailure(taskId, error);
                    log.warn("调研任务执行退出 taskId={} target={} thread={} elapsedMs={} errorType={}",
                            taskId, task.target(), Thread.currentThread().getName(), elapsed(startedAt),
                            error.getClass().getSimpleName());
                    result.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException error) {
            finishFailure(taskId, error);
            result.completeExceptionally(error);
        }
        return new Submission(taskId, result.minimalCompletionStage());
    }

    /** 逻辑取消，阻止迟到结果写回；已在途的网络调用由其超时机制收尾。 */
    public ResearchTask cancelTask(String taskId) {
        ResearchTask cancelled = tasks.cancelTask(taskId);
        CompletableFuture<CollectionResult> result = pending.get(taskId);
        if (result != null) result.completeExceptionally(new CancellationException("调研任务已取消"));
        return cancelled;
    }

    private CollectionResult run(String taskId, long submittedAt, long startedAt) {
        checkActive(taskId);
        ResearchTask running = tasks.updateTaskStatus(taskId, TaskStatus.RUNNING, "正在执行第一步");
        log.info("调研任务开始执行 taskId={} target={} thread={} queueWaitMs={}",
                taskId, running.target(), Thread.currentThread().getName(),
                TimeUnit.NANOSECONDS.toMillis(startedAt - submittedAt));
        tasks.updateNodeStatus(taskId, "identity", 0, NodeStatus.RUNNING, "核验身份、采集数据并分析", null);
        CollectionResult result = identity.collect(running.target(), taskId, () -> stopped(taskId));
        checkActive(taskId);
        if (result.identity() == null) {
            tasks.updateNodeStatus(taskId, "identity", 1, NodeStatus.FAILED, "身份核验未通过", result.message());
            ResearchTask finished = tasks.finishTaskWithResult(taskId, TaskStatus.FAILED, "身份核验未通过，已停止后续步骤", result);
            return logFinished(finished, result, startedAt);
        }
        boolean complete = "COLLECTED".equals(result.status()) && result.analysis() != null
                && "COMPLETED".equals(result.analysis().status());
        tasks.updateNodeStatus(taskId, "identity", 1, complete ? NodeStatus.COMPLETED : NodeStatus.PARTIAL,
                result.message(), null);
        for (var node : running.nodes()) {
            if (!"identity".equals(node.nodeId())) {
                tasks.updateNodeStatus(taskId, node.nodeId(), 0, NodeStatus.SKIPPED, "本步骤尚未接入", null);
            }
        }
        ResearchTask finished = tasks.finishTaskWithResult(taskId, TaskStatus.PARTIAL, "第一步已结束；第2–7步尚未接入，请查看采集与分析缺口", result);
        return logFinished(finished, result, startedAt);
    }

    private CollectionResult logFinished(ResearchTask task, CollectionResult result, long startedAt) {
        log.info("调研任务执行结束 taskId={} target={} thread={} status={} elapsedMs={}",
                task.taskId(), task.target(), Thread.currentThread().getName(), task.status(), elapsed(startedAt));
        return result;
    }

    private static long elapsed(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    private boolean stopped(String taskId) {
        return stopping.get() || tasks.getTask(taskId).status().isTerminal();
    }

    private void checkActive(String taskId) {
        if (stopped(taskId) || Thread.currentThread().isInterrupted()) throw new CancellationException("任务已结束或服务已关闭");
    }

    private void finishFailure(String taskId, RuntimeException error) {
        try {
            ResearchTask task = tasks.getTask(taskId);
            if (task.status().isTerminal()) return;
            if (stopping.get()) {
                tasks.updateTaskStatus(taskId, TaskStatus.INTERRUPTED, "服务正在关闭，本次调研中断");
            } else {
                String message = error instanceof RejectedExecutionException ? "执行线程池繁忙，任务未能启动"
                        : "调研执行异常，已保留已有步骤状态";
                var node = task.nodes().stream().filter(n -> "identity".equals(n.nodeId())).findFirst().orElseThrow();
                if (task.status() == TaskStatus.RUNNING && !node.status().isTerminal()) {
                    tasks.updateNodeStatus(taskId, "identity", node.attempt(), NodeStatus.FAILED, message, message);
                }
                tasks.updateTaskStatus(taskId, TaskStatus.FAILED, message);
            }
        } catch (RuntimeException persistenceError) {
            // 并发终态优先；真正的存储故障不能伪装成已成功写入失败状态。
            error.addSuppressed(persistenceError);
            log.warn("任务终结状态写入未成功 taskId={} errorType={}", taskId, persistenceError.getClass().getSimpleName());
        }
        log.warn("调研执行失败 taskId={} errorType={}", taskId, error.getClass().getSimpleName());
    }

    /** Spring销毁执行池之前，先终结排队及运行任务，避免队列被丢弃后永远显示等待中。 */
    @PreDestroy
    public void shutdown() {
        stopping.set(true);
        pending.forEach((taskId, future) -> {
            CancellationException interrupted = new CancellationException("调研服务正在关闭");
            finishFailure(taskId, interrupted);
            future.completeExceptionally(interrupted);
        });
    }
}
