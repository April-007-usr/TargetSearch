package com.targetsearch.service;

import com.targetsearch.agents.StructureAgent;
import com.targetsearch.agents.BiologyAgent;
import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.task.*;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Function;

/** 共享身份门槛后调度第一、二、三步独立分支；协调回调不占线程等待同池子任务。 */
@Service
public class ResearchOrchestrator {
    private static final Logger log = LoggerFactory.getLogger(ResearchOrchestrator.class);
    private final TaskService tasks;
    private final IdentityCollectionService identity;
    private final StructureService structure;
    private final StructureAgent structureAgent;
    private final BiologyService biology;
    private final BiologyAgent biologyAgent;
    private final ExecutorService executor;
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final ConcurrentMap<String, Run> pending = new ConcurrentHashMap<>();
    private final JsonMapper json = JsonMapper.builder().build();

    private static final class Run {
        final String taskId;
        final long submittedAt = System.nanoTime();
        final CompletableFuture<CollectionResult> result = new CompletableFuture<>();
        final Set<Future<?>> work = ConcurrentHashMap.newKeySet();
        long startedAt;
        Run(String taskId) { this.taskId = taskId; }
    }
    private record Branch(String nodeId, CollectionResult result, NodeStatus status) {}

    public ResearchOrchestrator(TaskService tasks, IdentityCollectionService identity,
            StructureService structure, StructureAgent structureAgent,
            BiologyService biology, BiologyAgent biologyAgent,
            @Qualifier("workflowExecutor") ExecutorService executor) {
        this.tasks = tasks;
        this.identity = identity;
        this.structure = structure;
        this.structureAgent = structureAgent;
        this.biology = biology;
        this.biologyAgent = biologyAgent;
        this.executor = executor;
    }

    /** result只读地暴露异步结果；取消应调用cancelTask。 */
    public record Submission(String taskId, CompletionStage<CollectionResult> result) {}

    public Submission submit(String target) {
        if (stopping.get()) throw new RejectedExecutionException("调研服务正在关闭");
        ResearchTask task = tasks.createTask(target);
        Run run = new Run(task.taskId());
        pending.put(run.taskId, run);
        run.result.whenComplete((value, error) -> {
            pending.remove(run.taskId, run);
            if (error != null) run.work.forEach(future -> future.cancel(true));
        });
        schedule(run, () -> { start(run); return null; }).whenComplete((ignored, error) -> {
            if (error != null) fail(run, error);
        });
        return new Submission(run.taskId, run.result.minimalCompletionStage());
    }

    /** 先提交取消终态，再中断本地协调任务；迟到结果不能写回。 */
    public ResearchTask cancelTask(String taskId) {
        ResearchTask cancelled = tasks.cancelTask(taskId);
        Run run = pending.get(taskId);
        if (run != null) run.result.completeExceptionally(new CancellationException("调研任务已取消"));
        return cancelled;
    }

    /** 只启动分支、注册汇总回调，不join/get工作流线程池中的子任务。 */
    private void start(Run run) {
        checkActive(run.taskId);
        run.startedAt = System.nanoTime();
        ResearchTask running = tasks.updateTaskStatus(run.taskId, TaskStatus.RUNNING, "核验身份后调度第1、2、3步独立分支");
        log.info("调研任务开始执行 taskId={} target={} thread={} queueWaitMs={}", run.taskId, running.target(),
                Thread.currentThread().getName(), TimeUnit.NANOSECONDS.toMillis(run.startedAt - run.submittedAt));
        tasks.updateNodeStatus(run.taskId, "identity", 0, NodeStatus.RUNNING, "核验身份，随后采集并分析第一步", null);
        TargetIdentityResolver.Resolved resolved = identity.resolveIdentity(running.target(), () -> stopped(run.taskId));
        checkActive(run.taskId);
        if (resolved.identity() == null) {
            CollectionResult result = new CollectionResult(run.taskId, running.target(), "IDENTITY_UNRESOLVED", null,
                    elapsed(run.startedAt), resolved.error(), resolved.sources(), List.of("身份核验未通过，未启动业务分支或模型分析"), null);
            tasks.updateNodeStatus(run.taskId, "identity", 1, NodeStatus.FAILED, "身份核验未通过", resolved.error());
            ResearchTask finished = tasks.finishTaskWithResult(run.taskId, TaskStatus.FAILED, "身份核验未通过，已停止后续步骤", result);
            logFinished(finished, run);
            run.result.complete(result);
            return;
        }
        tasks.updateNodeStatus(run.taskId, "structure", 0, NodeStatus.QUEUED, "身份已核验，等待结构分支调度", null);
        tasks.updateNodeStatus(run.taskId, "biology", 0, NodeStatus.QUEUED, "身份已核验，等待生物学分支调度", null);
        for (var node : running.nodes()) {
            if (!Set.of("identity", "biology", "structure").contains(node.nodeId()))
                tasks.updateNodeStatus(run.taskId, node.nodeId(), 0, NodeStatus.SKIPPED, "本步骤尚未接入", null);
        }
        CompletableFuture<Branch> first = branch(run, "identity", resolved,
                () -> identity.collectAfterIdentity(running.target(), run.taskId, resolved, () -> stopped(run.taskId)));
        CompletableFuture<Branch> second = branch(run, "biology", resolved, () -> analyze(run, "biology", resolved,
                biology.collectAfterIdentity(running.target(), run.taskId, resolved, () -> stopped(run.taskId)),
                collected -> biologyAgent.analyze(collected, () -> stopped(run.taskId))));
        CompletableFuture<Branch> third = branch(run, "structure", resolved, () -> analyze(run, "structure", resolved,
                structure.collectAfterIdentity(running.target(), run.taskId, resolved, () -> stopped(run.taskId)),
                collected -> structureAgent.analyze(collected, () -> stopped(run.taskId))));
        first.thenCombine(second, List::of)
                .thenCombine(third, (pair, three) -> finish(run, resolved, List.of(pair.get(0), pair.get(1), three)))
                .whenComplete((result, error) -> {
            if (error != null) fail(run, error);
            else run.result.complete(result);
        });
    }

    /** 模型失败仍保留该分支采集数据；动态工具证据同时进入下载结果与引用来源。 */
    private CollectionResult analyze(Run run, String nodeId, TargetIdentityResolver.Resolved resolved,
            CollectionResult collected, Function<CollectionResult, Analysis> call) {
        checkActive(run.taskId);
        if (!run.taskId.equals(collected.requestId()) || !resolved.identity().equals(collected.identity()))
            throw new IllegalStateException("采集返回的任务编号或身份不一致");
        Analysis analysis;
        try { analysis = Objects.requireNonNull(call.apply(collected)); }
        catch (RuntimeException error) {
            checkActive(run.taskId);
            log.warn("分支模型分析异常 taskId={} node={} errorType={}", run.taskId, nodeId, error.getClass().getSimpleName());
            analysis = failedAnalysis(nodeId, "模型分析执行异常，已保留采集数据；未自动重试");
        }
        checkActive(run.taskId);
        List<SourceResult> sources = new ArrayList<>(collected.sources());
        sources.addAll(analysis.toolSources());
        boolean toolComplete = analysis.toolSources().stream().allMatch(source -> source.complete()
                && (source.status() == SourceStatus.SUCCESS || source.status() == SourceStatus.NO_HITS));
        return new CollectionResult(collected.requestId(), collected.target(), toolComplete ? collected.status() : "PARTIAL", collected.identity(),
                collected.elapsedMs() + analysis.elapsedMs(), analysis.message(), List.copyOf(sources), collected.limitations(), analysis);
    }

    private CompletableFuture<Branch> branch(Run run, String nodeId, TargetIdentityResolver.Resolved resolved,
            Supplier<CollectionResult> collect) {
        long queuedAt = System.nanoTime();
        return schedule(run, () -> {
            checkActive(run.taskId);
            if (!nodeId.equals("identity")) tasks.updateNodeStatus(run.taskId, nodeId, 0, NodeStatus.RUNNING,
                    nodeId.equals("biology") ? "采集生物学文献并分析证据" : "采集结构并分析证据", null);
            log.info("调研分支开始 taskId={} node={} thread={} queueWaitMs={}", run.taskId, nodeId,
                    Thread.currentThread().getName(), elapsed(queuedAt));
            return Objects.requireNonNull(collect.get());
        }).handle((result, error) -> {
            checkActive(run.taskId);
            NodeStatus status;
            String errorMessage = null;
            if (error != null) {
                Throwable cause = unwrap(error);
                errorMessage = cause instanceof RejectedExecutionException ? "工作流线程池繁忙，本分支未能启动"
                        : "本分支执行异常，已保留其他分支结果；未自动重试";
                log.warn("调研分支失败 taskId={} node={} errorType={}", run.taskId, nodeId, cause.getClass().getSimpleName());
                result = new CollectionResult(run.taskId, resolved.identity().symbol(), "PARTIAL", resolved.identity(),
                        elapsed(queuedAt), errorMessage, List.of(), List.of(errorMessage), failedAnalysis(nodeId, errorMessage));
                status = NodeStatus.FAILED;
            } else {
                if (!run.taskId.equals(result.requestId()) || !resolved.identity().equals(result.identity()))
                    throw new IllegalStateException("分支返回的任务编号或身份不一致");
                status = "COLLECTED".equals(result.status()) && result.analysis() != null
                        && "COMPLETED".equals(result.analysis().status()) ? NodeStatus.COMPLETED : NodeStatus.PARTIAL;
            }
            var node = tasks.getTask(run.taskId).nodes().stream().filter(n -> n.nodeId().equals(nodeId)).findFirst().orElseThrow();
            tasks.updateNodeStatus(run.taskId, nodeId, node.attempt(), status, result.message(), errorMessage);
            log.info("调研分支结束 taskId={} node={} status={} elapsedMs={}", run.taskId, nodeId, status, elapsed(queuedAt));
            return new Branch(nodeId, result, status);
        });
    }

    private CollectionResult finish(Run run, TargetIdentityResolver.Resolved resolved, List<Branch> branches) {
        checkActive(run.taskId);
        Map<String, SourceResult> sources = new LinkedHashMap<>();
        resolved.sources().forEach(source -> sources.put(source.source(), source));
        Set<String> limitations = new LinkedHashSet<>();
        limitations.add("本次接入第1、2、3步；第4、5、6、7步尚未接入，结果不是完整七步报告。");
        List<SectionAnalysis> sections = new ArrayList<>();
        List<InputCoverage> coverage = new ArrayList<>();
        ObjectNode guide = json.createObjectNode().put("evidenceId", "methods:interpretation");
        List<String> answers = new ArrayList<>();
        boolean analyzed = true, timedOut = false;
        long analysisElapsed = 0;
        for (Branch branch : branches) {
            CollectionResult result = branch.result();
            result.sources().forEach(source -> sources.putIfAbsent(source.source(), source));
            limitations.addAll(result.limitations());
            Analysis analysis = result.analysis();
            analyzed &= analysis != null && "COMPLETED".equals(analysis.status());
            if (analysis == null) continue;
            timedOut |= "TIMED_OUT".equals(analysis.status());
            analysisElapsed += analysis.elapsedMs();
            sections.addAll(analysis.sections());
            coverage.addAll(analysis.inputCoverage());
            if (analysis.answer() != null && !analysis.answer().isBlank()) answers.add(analysis.answer());
            if (analysis.interpretationGuide() != null) {
                String prefix = branch.nodeId() + "_";
                for (var entry : analysis.interpretationGuide().properties())
                    if (!entry.getKey().equals("evidenceId")) guide.set(prefix + entry.getKey(), entry.getValue().deepCopy());
            }
        }
        List<SourceResult> toolSources = branches.stream().map(b -> b.result().analysis()).filter(Objects::nonNull)
                .flatMap(analysis -> analysis.toolSources().stream()).toList();
        Analysis merged = new Analysis(analyzed ? "COMPLETED" : timedOut ? "TIMED_OUT" : "FAILED",
                String.join("\n\n", answers), analysisElapsed, analyzed ? "第1、2、3步分析已生成；其余步骤尚未接入"
                : "部分分支分析失败或未完成，已保留成功章节、结构清单与原始数据；未自动重试", List.copyOf(coverage), List.copyOf(sections), guide, toolSources);
        boolean collected = branches.stream().allMatch(b -> "COLLECTED".equals(b.result().status()));
        boolean usable = branches.stream().anyMatch(b -> b.status() == NodeStatus.COMPLETED || b.status() == NodeStatus.PARTIAL);
        CollectionResult result = new CollectionResult(run.taskId, resolved.identity().symbol(), collected ? "COLLECTED" : "PARTIAL",
                resolved.identity(), elapsed(run.startedAt), "第1、2、3步已结束；请结合分支状态与证据缺口阅读", List.copyOf(sources.values()),
                List.copyOf(limitations), merged);
        ResearchTask finished = tasks.finishTaskWithResult(run.taskId, usable ? TaskStatus.PARTIAL : TaskStatus.FAILED,
                usable ? "第1、2、3步已结束；其余四步尚未接入，已保留本次结果与缺口" : "第1、2、3步均执行失败，已保留身份及诊断信息", result);
        logFinished(finished, run);
        return result;
    }

    private Analysis failedAnalysis(String nodeId, String message) {
        String id = switch (nodeId) { case "identity" -> "1"; case "biology" -> "2"; default -> "3"; };
        String title = switch (nodeId) { case "identity" -> "第一步 靶点身份与可药性"; case "biology" -> "第二步 生物学与通路"; default -> "第三步 PDB 结构实查"; };
        return new Analysis("FAILED", "", 0, message, List.of(),
                List.of(new SectionAnalysis(id, title, "FAILED", "", 0, message, List.of())), null);
    }

    /** 跟踪实际FutureTask，使取消/关闭能中断协调工作；done将异常传给完成回调。 */
    private <T> CompletableFuture<T> schedule(Run run, Supplier<T> work) {
        CompletableFuture<T> completion = new CompletableFuture<>();
        FutureTask<T> task = new FutureTask<>(work::get) {
            @Override protected void done() {
                run.work.remove(this);
                try { completion.complete(get()); }
                catch (ExecutionException error) { completion.completeExceptionally(error.getCause()); }
                catch (CancellationException error) { completion.completeExceptionally(error); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); completion.completeExceptionally(error); }
            }
        };
        run.work.add(task);
        try {
            if (stopping.get() || run.result.isDone()) throw new CancellationException("任务已结束或服务已关闭");
            executor.execute(task);
        } catch (RuntimeException error) {
            completion.completeExceptionally(error);
            task.cancel(false);
        }
        return completion;
    }

    private void fail(Run run, Throwable error) {
        if (run.result.isDone()) return;
        Throwable cause = unwrap(error);
        RuntimeException failure = cause instanceof RuntimeException runtime ? runtime : new IllegalStateException("调研执行异常");
        finishFailure(run.taskId, failure);
        run.result.completeExceptionally(failure);
    }

    private void logFinished(ResearchTask task, Run run) {
        log.info("调研任务执行结束 taskId={} target={} thread={} status={} elapsedMs={}", task.taskId(), task.target(),
                Thread.currentThread().getName(), task.status(), elapsed(run.startedAt));
    }

    private boolean stopped(String taskId) { return stopping.get() || tasks.getTask(taskId).status().isTerminal(); }
    private void checkActive(String taskId) {
        if (stopped(taskId) || Thread.currentThread().isInterrupted()) throw new CancellationException("任务已结束或服务已关闭");
    }

    private void finishFailure(String taskId, RuntimeException error) {
        try {
            ResearchTask task = tasks.getTask(taskId);
            if (task.status().isTerminal()) return;
            if (stopping.get()) tasks.updateTaskStatus(taskId, TaskStatus.INTERRUPTED, "服务正在关闭，本次调研中断");
            else {
                String message = error instanceof RejectedExecutionException ? "执行线程池繁忙，任务未能启动" : "调研编排异常，已保留已有步骤状态";
                // 门槛失败时尚无并发分支，可明确标记identity失败；
                // 分支已放行后直接原子关闭整体任务，避免与另一个分支的终态更新竞争。
                boolean gate = task.nodes().stream().anyMatch(n -> n.nodeId().equals("structure") && n.status() == NodeStatus.BLOCKED);
                if (gate) {
                    var node = task.nodes().stream().filter(n -> n.nodeId().equals("identity")).findFirst().orElseThrow();
                    if (node.status() == NodeStatus.RUNNING) tasks.updateNodeStatus(taskId, "identity", node.attempt(), NodeStatus.FAILED, message, message);
                }
                tasks.updateTaskStatus(taskId, TaskStatus.FAILED, message);
            }
        } catch (RuntimeException persistenceError) {
            error.addSuppressed(persistenceError);
            log.warn("任务终结状态写入未成功 taskId={} errorType={}", taskId, persistenceError.getClass().getSimpleName());
        }
        log.warn("调研执行失败 taskId={} errorType={}", taskId, error.getClass().getSimpleName());
    }

    private static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause() != null) error = error.getCause();
        return error;
    }
    private static long elapsed(long startedAt) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt); }

    @PreDestroy public void shutdown() {
        stopping.set(true);
        pending.forEach((taskId, run) -> {
            CancellationException interrupted = new CancellationException("调研服务正在关闭");
            finishFailure(taskId, interrupted);
            run.result.completeExceptionally(interrupted);
        });
    }
}
